/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Copyright 2021 Querqy for OpenSearch Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package querqy.opensearch;

import static querqy.lucene.PhraseBoosting.makePhraseFieldsBoostQuery;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.DelegatingAnalyzerWrapper;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.Query;
import org.opensearch.core.common.bytes.BytesArray;
import org.opensearch.common.lucene.search.Queries;
import org.opensearch.common.xcontent.XContentHelper;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.core.xcontent.XContentParser;
import org.opensearch.index.mapper.MappedFieldType;
import org.opensearch.index.query.QueryShardContext;
import org.opensearch.index.query.Rewriteable;
import querqy.json.JsonProvider;
import querqy.lucene.rewrite.infologging.InfoLogging;
import querqy.lucene.rewrite.infologging.InfoLoggingContext;
import querqy.opensearch.infologging.OpenSearchInfoLoggingContext;
import querqy.opensearch.json.XContentJsonProvider;
import querqy.opensearch.infologging.InfoLoggingSpecProvider;
import querqy.opensearch.query.BoostingQueries;
import querqy.opensearch.query.Generated;
import querqy.opensearch.query.InfoLoggingSpec;
import querqy.opensearch.query.PhraseBoosts;
import querqy.opensearch.query.QuerqyQueryBuilder;
import querqy.opensearch.query.QueryBuilderRawQuery;
import querqy.opensearch.query.Rewriter;
import querqy.opensearch.query.RewrittenQueries;
import querqy.lucene.LuceneSearchEngineRequestAdapter;
import querqy.lucene.PhraseBoosting.PhraseBoostFieldParams;
import querqy.lucene.QuerySimilarityScoring;
import querqy.lucene.rewrite.SearchFieldsAndBoosting;
import querqy.lucene.rewrite.cache.TermQueryCache;
import querqy.model.QuerqyQuery;
import querqy.model.RawQuery;
import querqy.model.StringRawQuery;
import querqy.parser.QuerqyParser;
import querqy.rewrite.QueryRewriter;
import querqy.rewrite.RewriteChain;
import querqy.rewrite.RewriteLoggingConfig;
import querqy.rewrite.RewriterFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;


/**
 *  Rewriters will access params using prefix 'querqy.&lt;rewriter id&gt;....
 */
public class DismaxSearchEngineRequestAdapter implements LuceneSearchEngineRequestAdapter, InfoLoggingSpecProvider {

    private final RewriteChain rewriteChain;
    private final QueryShardContext shardContext;
    final OpenSearchInfoLoggingContext infoLoggingContext;
    private final QuerqyQueryBuilder queryBuilder;
    private final Map<String, Object> context = new HashMap<>();
    private final RewriteLoggingConfig rewriteLoggingConfig;

    public DismaxSearchEngineRequestAdapter(final QuerqyQueryBuilder queryBuilder,
                                            final RewriteChain rewriteChain,
                                            final QueryShardContext shardContext,
                                            final InfoLogging infoLogging) {
        this.shardContext = shardContext;
        this.rewriteChain = rewriteChain;
        this.queryBuilder = queryBuilder;
        infoLoggingContext = (infoLogging != null) ? new OpenSearchInfoLoggingContext(infoLogging, this) : null;
        rewriteLoggingConfig = createRewriteLoggingConfig(infoLogging, queryBuilder.getInfoLoggingSpec());
    }

    /**
     * <p>Get the query string that should be parsed into the main query.</p>
     *
     * <p>Must be neither null or nor empty.</p>
     *
     * @return The query string.
     */
    @Override
    public String getQueryString() {
        return queryBuilder.getMatchingQuery().getQueryString();
    }

    /**
     * <p>Does this query string mean 'match all documents'?</p>
     *
     * @param queryString The query string.
     * @return true if the  query string means 'match all documents' and false otherwise
     */
    @Override
    public boolean isMatchAllQuery(final String queryString) {
        // TODO: do we want this?
        return false;
    }

    /**
     * <p>Should the query results be scored?</p>
     *
     * <p>This should return false for filter queries. If this method returns false, no boost queries will be used
     * (neither those from Querqy query rewriting nor those that were passed in request parameters).</p>
     *
     * @return true if the query results should be scored and false otherwise
     */
    @Override
    public boolean needsScores() {
        // TODO: should we allow to switch this off?
        return true;
    }

    /**
     * <p>Get the analyzer for applying text analysis to query terms.</p>
     *
     * <p>This will normally be an {@link Analyzer} that delegates to other Analyzers based on the given query fields.</p>
     *
     * @return The query analyzer.
     */
    @Override
    public Analyzer getQueryAnalyzer() {
        return new MapperAnalyzerWrapper(mappedFieldType -> mappedFieldType.getTextSearchInfo().getSearchAnalyzer());


    }

    /**
     * Get an optional {@link TermQueryCache}
     *
     * @return The optional TermQueryCache
     */
    @Override
    public Optional<TermQueryCache> getTermQueryCache() {
        // TODO
        return Optional.empty();
    }

    /**
     * <p>Should Querqy boost queries be added to the main query? - yes, as we will not have control over
     * re-rank queries from within the query builder.</p>
     *
     * @return Always true
     */
    @Override
    public boolean addQuerqyBoostQueriesToMainQuery() {
        return true;
    }


    @Override
    public Optional<QuerySimilarityScoring> getUserQuerySimilarityScoring() {
        return queryBuilder.getMatchingQuery().getSimilarityScoring();
    }

    @Override
    public Optional<QuerySimilarityScoring> getBoostQuerySimilarityScoring() {
        final BoostingQueries boostingQueries = queryBuilder.getBoostingQueries();
        if (boostingQueries == null) {
            return Optional.empty();
        }
        return boostingQueries.getRewrittenQueries().map(RewrittenQueries::getSimilarityScoring);
    }

    /**
     * <p>Get the query fields and their weights for the query entered by the user.</p>
     *
     * @return A map of field names and field boost factors.
     * @see #getGeneratedQueryFieldsAndBoostings()
     */
    @Override
    public Map<String, Float> getQueryFieldsAndBoostings() {
        return queryBuilder.getQueryFieldsAndBoostings();
    }

    /**
     * <p>Get the query fields and their weights for queries that were generated during query rewriting.</p>
     *
     * <p>If this method returns an empty map, the map returned by {@link #getQueryFieldsAndBoostings()} will also be
     * used for generated queries.</p>
     *
     * @return A map of field names and field boost factors, or an empty map.
     * @see #useFieldBoostingInQuerqyBoostQueries()
     */
    @Override
    public Map<String, Float> getGeneratedQueryFieldsAndBoostings() {
        return queryBuilder.getGenerated().map(Generated::getQueryFieldsAndBoostings).orElse(Collections.emptyMap());
    }

    @Override
    public Optional<QuerqyParser> createQuerqyParser() {
        // TODO
        return Optional.empty();
    }

    @Override
    public boolean useFieldBoostingInQuerqyBoostQueries() {
        final BoostingQueries boostingQueries = queryBuilder.getBoostingQueries();
        if (boostingQueries == null) {
            return true;
        }
        return boostingQueries.getRewrittenQueries().map(RewrittenQueries::isUseFieldBoosts).orElse(true);
    }

    @Override
    public Optional<Float> getTiebreaker() {
        return queryBuilder.getTieBreaker();
    }

    @Override
    public Optional<Float> getMultiMatchTiebreaker() {
        return Optional.empty();
    }

    /**
     * <p>Apply the 'minimum should match' setting of the request.</p>
     * <p>It will be the responsibility of the LuceneSearchEngineRequestAdapter implementation to derive the
     * 'minimum should match' setting from request parameters or other configuration.</p>
     * <p>The query parameter is the rewritten user query. {@link QueryRewriter}s shall guarantee to
     * preserve the number of top-level query clauses at query rewriting.</p>
     *
     * @param query The parsed and rewritten user query.
     * @return The query after application of 'minimum should match'
     * @see BooleanQuery#getMinimumNumberShouldMatch()
     */
    @Override
    public Query applyMinimumShouldMatch(final BooleanQuery query) {
        return Queries.applyMinimumShouldMatch(query, queryBuilder.getMinimumShouldMatch());
    }

    /**
     * Get the weight to be multiplied with the main Querqy query (the query entered by the user).
     *
     * @return An optional weight for the main query
     */
    @Override
    public Optional<Float> getUserQueryWeight() {
        return queryBuilder.getMatchingQuery().getWeight();
    }


    @Override
    public Optional<Float> getGeneratedFieldBoost() {
        final Optional<Generated> generated = queryBuilder.getGenerated();
        if (generated.isPresent()) {
            return generated.get().getFieldBoostFactor();
        } else {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Float> getPositiveQuerqyBoostWeight() {

        final BoostingQueries boostingQueries = queryBuilder.getBoostingQueries();
        if (boostingQueries == null) {
            return Optional.empty();
        }
        return boostingQueries.getRewrittenQueries().map(RewrittenQueries::getPositiveWeight);

    }

    @Override
    public Optional<Float> getNegativeQuerqyBoostWeight() {

        final BoostingQueries boostingQueries = queryBuilder.getBoostingQueries();
        if (boostingQueries == null) {
            return Optional.empty();
        }
        return boostingQueries.getRewrittenQueries().map(RewrittenQueries::getNegativeWeight);

    }

    /**
     * <p>Get the list of boost queries whose scores should be added to the score of the main query.</p>
     * <p>The queries are not a result of query rewriting but queries that may have been added as request parameters
     * (like 'bq' in Solr's Dismax query parser).</p>
     *
     * @param userQuery The user query parsed into a {@link QuerqyQuery}
     * @return The list of additive boost queries or an empty list if no such query exists.
     * @throws SyntaxException if a multiplicative boost query could not be parsed
     */
    @Override
    public List<Query> getAdditiveBoosts(final QuerqyQuery<?> userQuery) throws SyntaxException {

        //final PhraseBoosts phraseBoosts = queryBuilder.getPhraseBoosts();
        final BoostingQueries boostingQueries = queryBuilder.getBoostingQueries();
        if (boostingQueries != null) {
            final PhraseBoosts phraseBoosts = boostingQueries.getPhraseBoosts();
            if (phraseBoosts != null) {

                final List<Query> boosts = new ArrayList<>(1);
                final List<PhraseBoostFieldParams> phraseBoostFieldParams = phraseBoosts.toPhraseBoostFieldParams();
                if (phraseBoostFieldParams == null || phraseBoostFieldParams.isEmpty()) {
                    return boosts;
                }

                makePhraseFieldsBoostQuery(userQuery, phraseBoostFieldParams, phraseBoosts.getTieBreaker(),
                        getQueryAnalyzer()).ifPresent(boosts::add);
                return boosts;

            }
        }
        return Collections.emptyList();
    }

    /**
     * <p>Get the list of boost queries whose scores should be multiplied to the score of the main query.</p>
     * <p>The queries are
     * not a result of query rewriting but queries that may have been added as request parameters (like 'boost'
     * in Solr's Extended Dismax query parser).</p>
     *
     * @param userQuery The user query parsed into a {@link QuerqyQuery}
     * @return The list of multiplicative boost queries or an empty list if no such query exists.
     * @throws SyntaxException if a multiplicative boost query could not be parsed
     */
    @Override
    public List<Query> getMultiplicativeBoosts(final QuerqyQuery<?> userQuery) throws SyntaxException {
        return Collections.emptyList();
    }

    @Override
    public Optional<Query> parseRankQuery() throws SyntaxException {
        return Optional.empty();
    }

    /**
     * <p>Parse a {@link RawQuery}. The RawQuery must be of type {@link QueryBuilderRawQuery} or {@link StringRawQuery}.</p>
     * <p>The query builder is rewritten against the shard context before {@code toQuery(...)}: a raw query is not part
     * of the search request's query tree, so OpenSearch's own rewrite phase never sees it, and some builders only work
     * after a rewrite (e.g. {@code wildcard} on an unmapped field, which becomes {@code match_none}, and otherwise
     * throws "Rewrite first"). Rewrites that need async actions, such as a {@code terms} lookup, are still not
     * supported here.</p>
     *
     * @param rawQuery The raw query.
     * @return The Query parsed from the RawQuery.
     * @throws SyntaxException @throws SyntaxException if the raw query query could not be parsed
     */
    @Override
    public Query rawQueryToQuery(final RawQuery rawQuery) throws SyntaxException {

        try {
            if (rawQuery instanceof QueryBuilderRawQuery) {
                return Rewriteable.rewrite(((QueryBuilderRawQuery) rawQuery).getQueryBuilder(), shardContext)
                        .toQuery(shardContext);
            }
            if (rawQuery instanceof StringRawQuery) {
                final XContentParser parser = XContentHelper.createParser(shardContext.getXContentRegistry(), null,
                        new BytesArray(((StringRawQuery) rawQuery).getQueryString()), XContentType.JSON);

                return Rewriteable.rewrite(shardContext.parseInnerQueryBuilder(parser), shardContext)
                        .toQuery(shardContext);
            }

            throw new IllegalArgumentException("Cannot handle RawQuery of type "+ rawQuery.getClass().getName());


        } catch (final IOException e) {
            throw new SyntaxException("Error parsing raw query", e);
        }

    }

    @Override
    public Optional<SearchFieldsAndBoosting.FieldBoostModel> getFieldBoostModel() {
        return queryBuilder.getFieldBoostModel();
    }

    /**
     * <p>Get the rewrite chain to be applied to the user query.</p>
     *
     * @return The rewrite chain.
     */
    @Override
    public RewriteChain getRewriteChain() {
        return rewriteChain;
    }

    /**
     * <p>Get a map to hold context information while rewriting the query.</p>
     *
     * @return A non-null context map.
     */
    @Override
    public Map<String, Object> getContext() {
        return context;
    }

    /**
     * Get request parameter as String
     *
     * @param name the parameter name
     * @return the optional parameter value
     */
    @Override
    public Optional<String> getRequestParam(final String name) {
        return getParam(name);
    }

    <T> Optional<T> getParam(final String name) {

        final String[] parts = name.split("\\.");
        if (parts.length < 3 || !"querqy".equals(parts[0])) {
            return Optional.empty();
        }

        final String rewriterId = parts[1];
        for (final Rewriter rewriter : queryBuilder.getRewriters()) {
            if (rewriterId.equals(rewriter.getName())) {
                return getRewriterParam(rewriter, Arrays.copyOfRange(parts, 2, parts.length));
            }
        }

        return Optional.empty();

    }

    @SuppressWarnings("unchecked")
    <T> Optional<T> getRewriterParam(final Rewriter rewriter, final String[] path) {

        final Map<String, Object> params = rewriter.getParams();
        if (params == null) {
            return Optional.empty();
        }

        Map<String, Object> current = params;
        final int len = path.length - 1;
        for (int i = 0; i < len; i++) {
            current = (Map<String, Object>) current.get(path[i]);
            if (current == null) {
                return Optional.empty();
            }
        }

        return Optional.ofNullable((T) current.get(path[len]));


    }

    /**
     * Get request parameter as an array of Strings
     *
     * @param name the parameter name
     * @return the parameter value String array (String[0] if not set)
     */
    @Override
    @SuppressWarnings("unchecked")
    public String[] getRequestParams(final String name) {
        final String[] parts = name.split("\\.");
        if (parts.length < 3 || !"querqy".equals(parts[0])) {
            return new String[0];
        }

        final String rewriterId = parts[1];
        for (final Rewriter rewriter : queryBuilder.getRewriters()) {
            if (rewriterId.equals(rewriter.getName())) {
                final Map<String, Object> params = rewriter.getParams();
                if (params == null) {
                    return new String[0];
                }

                Map<String, Object> current = params;
                final int len = parts.length - 1;
                for (int i = 2; i < len; i++) {
                    current = ( Map<String, Object>) current.get(parts[i]);
                    if (current == null) {
                        return new String[0];
                    }
                }
                final Object obj = current.get(parts[len]);
                if (obj == null) {
                    return new String[0];
                }
                if (obj instanceof String) {
                    return new String[] {obj.toString()};
                } else {
                    return (String[]) obj;
                }
            }
        }

        return new String[0];

    }

    /**
     * Get request parameter as Boolean
     *
     * @param name the parameter name
     * @return the optional parameter value
     */
    @Override
    public Optional<Boolean> getBooleanRequestParam(final String name) {
        return getParam(name);
    }

    /**
     * Get request parameter as Integer
     *
     * @param name the parameter name
     * @return the optional parameter value
     */
    @Override
    public Optional<Integer> getIntegerRequestParam(final String name) {
        return getParam(name);
    }

    /**
     * Get request parameter as Float
     *
     * @param name the parameter name
     * @return the optional parameter value
     */
    @Override
    public Optional<Float> getFloatRequestParam(final String name) {
        return getParam(name);
    }

    /**
     * Get request parameter as Double
     *
     * @param name the parameter name
     * @return the optional parameter value
     */
    @Override
    public Optional<Double> getDoubleRequestParam(final String name) {
        return getParam(name);
    }

    /**
     * <p>Get the per-request info logging. Return an empty option if logging hasn't been configured or was disabled
     * for this request.</p>
     *
     * @return the InfoLoggingContext object
     */
    @Override
    public Optional<InfoLoggingContext> getInfoLoggingContext() {
        return Optional.ofNullable(infoLoggingContext);
    }

    @Override
    public JsonProvider getJsonProvider() {
        return XContentJsonProvider.INSTANCE;
    }

    /**
     * <p>Should debug information be collected while rewriting the query?</p>
     * @return true if debug information shall be collected, false otherwise
     * @see #getContext()
     */
    @Override
    public boolean isDebugQuery() {
        return false;
    }

    @Override
    public RewriteLoggingConfig getRewriteLoggingConfig() {
        return rewriteLoggingConfig;
    }

    public QueryShardContext getSearchExecutionContext() {
        return shardContext;
    }

    @Override
    public Optional<InfoLoggingSpec> getInfoLoggingSpec() {
        return infoLoggingContext != null ? Optional.ofNullable(queryBuilder.getInfoLoggingSpec()) : Optional.empty();
    }

    private RewriteLoggingConfig createRewriteLoggingConfig(final InfoLogging infoLogging,
                                                            final InfoLoggingSpec infoLoggingSpec) {
        final RewriteLoggingConfig.RewriteLoggingConfigBuilder builder = RewriteLoggingConfig.builder();

        if (infoLoggingSpec == null) {
            builder.isActive(false);
            builder.hasDetails(false);
        } else {
            switch (infoLoggingSpec.getPayloadType()) {
                case DETAIL:
                    builder.isActive(true);
                    builder.hasDetails(true);
                    break;
                case REWRITER_ID:
                    builder.isActive(true);
                    builder.hasDetails(false);
                    break;
                default:
                    builder.isActive(false);
                    builder.hasDetails(false);

            }
        }

        if (infoLogging != null) {
            builder.includedRewriters(rewriteChain.getFactories().stream()
                    .map(RewriterFactory::getRewriterId)
                    .filter(infoLogging::isLoggingEnabledForRewriter)
                    .collect(Collectors.toSet()));
        }


        return builder.build();
    }

    class MapperAnalyzerWrapper extends DelegatingAnalyzerWrapper {

        private final Function<MappedFieldType, Analyzer> analyzerProvider;

        MapperAnalyzerWrapper(final Function<MappedFieldType, Analyzer> analyzerProvider) {
            super(Analyzer.PER_FIELD_REUSE_STRATEGY);
            this.analyzerProvider = analyzerProvider;
        }

        @Override
        protected Analyzer getWrappedAnalyzer(final String fieldName) {
            final MappedFieldType fieldType = shardContext.fieldMapper(fieldName);
            if (fieldType != null) {
                final Analyzer analyzer = analyzerProvider.apply(fieldType);
                if (analyzer != null) {
                    return analyzer;
                }
            }
            return shardContext.getIndexAnalyzers().getDefaultSearchAnalyzer();
        }
    }

}