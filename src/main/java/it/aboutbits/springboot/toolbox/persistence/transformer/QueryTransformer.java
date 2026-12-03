package it.aboutbits.springboot.toolbox.persistence.transformer;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.TemporalType;
import org.hibernate.query.NativeQuery;
import org.hibernate.query.Query;
import org.hibernate.query.spi.QueryImplementor;
import org.hibernate.query.spi.QueryParameterBinding;
import org.hibernate.query.spi.SqmQuery;
import org.hibernate.query.sqm.SqmQuerySource;
import org.hibernate.type.BindableType;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.support.PageableExecutionUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

@NullMarked
public final class QueryTransformer<T> {
    private final EntityManager entityManager;
    private final TupleTransformer<T> tupleTransformer;
    private @Nullable Query<?> unwrappedQuery = null;
    private boolean isNative = false;

    private QueryTransformer(EntityManager entityManager, Class<T> outputClass) {
        this.entityManager = entityManager;
        this.tupleTransformer = new TupleTransformer<>(outputClass);
    }

    /// Pass the `EntityManager` that created the query, because [#asPage(int, int)] can run the count query on a new
    /// `EntityManager` of the same factory.
    public static <T> QueryTransformer<T> of(EntityManager entityManager, Class<T> outputClass) {
        return new QueryTransformer<>(entityManager, outputClass);
    }

    public QueryTransformer<T> withQuery(jakarta.persistence.Query query) {
        if (query instanceof NativeQuery<?>) {
            this.isNative = true;
        }
        this.unwrappedQuery = query.unwrap(org.hibernate.query.Query.class);
        return this;
    }

    /// The count runs on the given query when its session is still open after the content is read. This is the case
    /// when the query was created in the current transaction, with an `EntityManager` bound to the thread, or with an
    /// application-managed `EntityManager`. In all other cases, the count runs on a second query that is created from
    /// the query string of an HQL query, so this method throws an [IllegalStateException] for a criteria query.
    public Page<T> asPage(Pageable pageable) {
        return asPage(pageable.getPageNumber(), pageable.getPageSize());
    }

    /// The count runs on the given query when its session is still open after the content is read. This is the case
    /// when the query was created in the current transaction, with an `EntityManager` bound to the thread, or with an
    /// application-managed `EntityManager`. In all other cases, the count runs on a second query that is created from
    /// the query string of an HQL query, so this method throws an [IllegalStateException] for a criteria query.
    public Page<T> asPage(int pageNumber, int pageSize) {
        return isNative ? asPageNativeQuery(pageNumber, pageSize) : asPageQuery(pageNumber, pageSize);
    }

    public List<T> asList() {
        return asList(null, null);
    }

    public Optional<T> asSingleResult() {
        var result = asList();
        if (result.isEmpty()) {
            return Optional.empty();
        }
        if (result.size() > 1) {
            throw new IllegalStateException("Single result query returned multiple results!");
        }
        return Optional.of(result.getFirst());
    }

    public T asSingleResultOrFail() {
        return asSingleResult()
                .orElseThrow(EntityNotFoundException::new);
    }

    private List<T> asList(@Nullable Integer pageNumber, @Nullable Integer pageSize) {
        if (unwrappedQuery == null) {
            throw new IllegalStateException("Query not set!");
        }

        unwrappedQuery.setTupleTransformer(
                tupleTransformer
        );

        if (pageSize != null && pageNumber != null) {
            unwrappedQuery
                    .setMaxResults(pageSize)
                    .setFirstResult(pageSize * pageNumber);
        }

        // noinspection unchecked
        return (List<T>) unwrappedQuery.getResultList();
    }

    private Page<T> asPageQuery(int pageNumber, int pageSize) {
        var query = unwrappedQuery;
        if (query == null) {
            throw new IllegalStateException("Query not set!");
        }

        var countOnCopy = copyCountQueryIfNeeded(query);

        var content = asList(pageNumber, pageSize);

        // The count runs only when the content does not show the total already.
        return PageableExecutionUtils.getPage(
                content,
                Pageable.ofSize(pageSize).withPage(pageNumber),
                () -> count(query, countOnCopy)
        );
    }

    // The shared EntityManager of Spring closes the EntityManager of a query after its first terminating call, when no
    // EntityManager of the thread owns the query. Then one query cannot give the content and the count. The session of
    // the query shows this after the content call. It stays open for a query that was created in the current
    // transaction, with Open EntityManager in View, or with an application-managed EntityManager. Then the count runs
    // on the same query, so it takes no second connection and keeps the filters of the session. An active transaction
    // or a bound EntityManager does not show it: a query that was created before the transaction is still closed.
    private static long count(Query<?> query, @Nullable LongSupplier countOnCopy) {
        if (query.getSession().isOpen()) {
            return query.getResultCount();
        }
        if (countOnCopy == null) {
            throw new IllegalStateException(
                    """
                    The session of the criteria query is closed after the content call, so the count cannot run. \
                    Create the query in the transaction that pages it, or use an HQL query."""
            );
        }
        return countOnCopy.getAsLong();
    }

    // Reads the query string and the bound parameters at once, because the query can be closed after the content call.
    // The count query is created only when the count is needed. Hibernate derives the count query from the parsed
    // query, so subqueries, aliases and the order by do not matter, and it counts the groups of a "group by" and the
    // rows of a "select distinct". Each named or positional binding is copied with its bind type and its temporal
    // precision. For this, the code uses types of Hibernate that are @Incubating: QueryImplementor,
    // QueryParameterBindings and QueryParameterBinding. SqmQuery is SPI, and the SQM statement and SqmQuerySource
    // belong to the incubating package org.hibernate.query.sqm. The code only reads the source from the SQM statement.
    // It uses no class from a .internal package.
    private @Nullable LongSupplier copyCountQueryIfNeeded(Query<?> query) {
        // Only an HQL query has a query string that can create a second query. For a criteria query, getQueryString()
        // returns a placeholder that is not a contract, so the source of the parsed statement decides.
        if (query.unwrap(SqmQuery.class).getSqmStatement().getQuerySource() != SqmQuerySource.HQL) {
            return null;
        }
        var queryString = query.getQueryString();

        // The values are copied here, because the bindings of the original query belong to a query that is closed later.
        var bindings = new ArrayList<Binding>();
        query.unwrap(QueryImplementor.class).getParameterBindings().visitBindings((parameter, binding) -> {
            if (binding.isBound()) {
                bindings.add(Binding.of(parameter.getName(), parameter.getPosition(), binding));
            }
        });

        return () -> {
            var entityManagerFactory = entityManager.getEntityManagerFactory();

            // With an EntityManager bound to the thread, the shared EntityManager uses it, so the count sees the
            // changes of the transaction that are not committed, and nothing must be closed.
            if (TransactionSynchronizationManager.hasResource(entityManagerFactory)) {
                return countOnCopy(entityManager, queryString, bindings);
            }

            // Without one, the count runs on its own EntityManager, which is closed after the count: before Spring
            // Framework 7.0.11, the shared EntityManager of Spring does not close the EntityManager of a query after
            // getResultCount(), and the connection then stays open.
            try (var countEntityManager = entityManagerFactory.createEntityManager()) {
                return countOnCopy(countEntityManager, queryString, bindings);
            }
        };
    }

    private static long countOnCopy(EntityManager countEntityManager, String queryString, List<Binding> bindings) {
        // The copy has no result type. So a query without a "from" clause, which gets its entity from the result type,
        // fails here. This is not supported.
        var countQuery = countEntityManager.createQuery(queryString).unwrap(QueryImplementor.class);
        var countBindings = countQuery.getParameterBindings();
        for (var binding : bindings) {
            if (binding.name() != null) {
                binding.copyTo(countBindings.getBinding(binding.name()));
            } else if (binding.position() != null) {
                binding.copyTo(countBindings.getBinding(binding.position()));
            }
        }
        return countQuery.getResultCount();
    }

    private Page<T> asPageNativeQuery(int pageNumber, int pageSize) {
        if (unwrappedQuery == null) {
            throw new IllegalStateException("Query not set!");
        }

        var queryString = unwrappedQuery.getQueryString().trim().replaceAll("\\R", " ");
        var countQueryString = "select count(*) from (" + queryString + ") as count";
        var parameters = unwrappedQuery.getParameters();
        var countQuery = isNative
                ? entityManager.createNativeQuery(countQueryString, Long.class)
                : entityManager.createQuery(countQueryString, Long.class);
        for (var parameter : parameters) {
            var value = unwrappedQuery.getParameterValue(parameter.getPosition());
            countQuery.setParameter(parameter.getPosition(), value);
        }

        var count = getCount(countQuery);
        var content = asList(pageNumber, pageSize);
        return new PageImpl<>(content, Pageable.ofSize(pageSize).withPage(pageNumber), count);
    }

    private static long getCount(jakarta.persistence.Query countQuery) {
        var countQueryResults = countQuery.getResultList();
        if (countQueryResults == null || countQueryResults.isEmpty()) {
            return 0L;
        }
        // Non-grouping query: return the first element, which is the result of count(*)
        return (long) countQueryResults.getFirst();
    }

    // TemporalType is deprecated, but we must make sure to handle it correctly, if still used
    @SuppressWarnings("deprecation")
    private record Binding(
            @Nullable String name,
            @Nullable Integer position,
            @Nullable BindableType<?> bindType,
            @Nullable TemporalType temporalPrecision,
            boolean multiValued,
            @Nullable Object value,
            @Nullable Collection<?> values
    ) {
        private static Binding of(
                @Nullable String name,
                @Nullable Integer position,
                QueryParameterBinding<?> source
        ) {
            var multiValued = source.isMultiValued();
            return new Binding(
                    name,
                    position,
                    source.getBindType(),
                    source.getExplicitTemporalPrecision(),
                    multiValued,
                    multiValued ? null : source.getBindValue(),
                    multiValued ? new ArrayList<>(source.getBindValues()) : null
            );
        }

        // The setters with a TemporalType are deprecated in Hibernate. They are used only for a parameter that was
        // bound with an explicit temporal precision.
        @SuppressWarnings({"unchecked", "rawtypes"})
        private void copyTo(QueryParameterBinding<?> target) {
            if (multiValued) {
                var boundValues = values == null ? List.of() : values;
                if (temporalPrecision != null) {
                    target.setBindValues(boundValues, temporalPrecision);
                } else if (bindType != null) {
                    target.setBindValues((Collection) boundValues, (BindableType) bindType);
                } else {
                    target.setBindValues(boundValues);
                }
            } else if (temporalPrecision != null) {
                target.setBindValue(value, temporalPrecision);
            } else {
                target.setBindValue(value, (BindableType) bindType);
            }
        }
    }
}
