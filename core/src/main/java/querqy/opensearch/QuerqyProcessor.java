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

import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.Query;
import org.opensearch.index.query.QueryShardContext;
import querqy.lucene.rewrite.infologging.InfoLogging;
import querqy.lucene.rewrite.infologging.Sink;
import querqy.model.ExpandedQuery;
import querqy.model.QuerqyQuery;
import querqy.opensearch.infologging.LogPayloadType;
import querqy.opensearch.infologging.SingleSinkInfoLogging;
import querqy.opensearch.query.InfoLoggingSpec;
import querqy.opensearch.query.QuerqyQueryBuilder;
import querqy.opensearch.query.Rewriter;
import querqy.lucene.LuceneQueries;
import querqy.lucene.LuceneSearchEngineRequestAdapter;
import querqy.lucene.QueryParsingController;
import querqy.rewrite.RewriteChain;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;


public class QuerqyProcessor {

    private static final RewriteChain EMPTY_REWRITE_CHAIN = new RewriteChain(Collections.emptyList());

    private RewriterShardContexts rewriterShardContexts;
    private Sink infoLoggingSink;

    public QuerqyProcessor(final RewriterShardContexts rewriterShardContexts, final Sink infoLoggingSink) {
        this.rewriterShardContexts = rewriterShardContexts;
        this.infoLoggingSink = infoLoggingSink;
    }

    /**
     * @return The sink for {@code info_logging} output (log4j in the plugin), or {@code null} if none was configured -
     *         also used by the {@code querqy_rewrite} search pipeline request processor, which rewrites on the
     *         coordinating node instead of per shard.
     */
    public Sink getInfoLoggingSink() {
        return infoLoggingSink;
    }

    public Query parseQuery(final QuerqyQueryBuilder queryBuilder, final QueryShardContext context)
            throws LuceneSearchEngineRequestAdapter.SyntaxException {

        final List<Rewriter> rewriters = queryBuilder.getRewriters();

        final RewriteChain rewriteChain;
        final Set<String> rewritersEnabledForLogging;
        if (rewriters == null || rewriters.isEmpty()) {

            rewriteChain = EMPTY_REWRITE_CHAIN;
            rewritersEnabledForLogging = Collections.emptySet();

        } else {

            final List<RewriterRef> rewriterRefs = rewriters.stream()
                    .map(rewriter -> new RewriterRef(rewriter.getName(), queryBuilder.effectiveRefreshMode(rewriter)))
                    .collect(Collectors.toList());

            final RewriteChainAndLogging rewriteChainAndLogging = rewriterShardContexts.getRewriteChain(
                    rewriterRefs, context);

            rewriteChain = rewriteChainAndLogging.rewriteChain;
            final InfoLoggingSpec infoLoggingSpec = queryBuilder.getInfoLoggingSpec();

            if ((infoLoggingSpec != null) && (infoLoggingSpec.getPayloadType() != LogPayloadType.NONE)
                    && !infoLoggingSpec.isLogged()) {

                infoLoggingSpec.setLogged(true);
                rewritersEnabledForLogging = rewriteChainAndLogging.rewritersEnabledForLogging;

            } else {
                rewritersEnabledForLogging = Collections.emptySet();
            }

        }

        final InfoLogging infoLogging = rewritersEnabledForLogging.isEmpty()
                ? null : new SingleSinkInfoLogging(infoLoggingSink, rewritersEnabledForLogging);

        final DismaxSearchEngineRequestAdapter requestAdapter =
                new DismaxSearchEngineRequestAdapter(queryBuilder, rewriteChain, context, infoLogging);

        final QueryParsingController controller = new QueryParsingController(requestAdapter);
        final LuceneQueries queries = controller.process();

        final Query query = assembleQuery(queries);
        if (infoLogging != null) {
            infoLogging.endOfRequest(requestAdapter);
        }
        return query;

    }

    /**
     * Runs only the Lucene query-building stage against an {@link ExpandedQuery} that was already parsed and
     * rewritten elsewhere - e.g. once, on the coordinating node, by the {@code querqy_rewrite} search pipeline
     * request processor - instead of running {@link #parseQuery}'s full per-shard parse + rewrite + build. Used by
     * {@link querqy.opensearch.query.QuerqyQueryBuilder#doToQuery} when the query builder carries a pre-rewritten
     * model (see its {@code setPreRewritten} / the {@code rewrittenExpandedQuery} field).
     * <p>
     * No rewrite chain runs here at all (an empty one is passed to the request adapter purely because {@link
     * DismaxSearchEngineRequestAdapter}'s constructor requires one; {@link QueryParsingController
     * #buildFromRewrittenQuery} never calls {@code getRewriteChain()}), and no per-shard {@code info_logging}/{@code
     * Sink} delivery applies either - rewriting already happened on the coordinator, so there is nothing new to log
     * shard-side in this mode; that data is instead captured directly by the request processor from its own
     * coordinator-side rewrite call (see the {@code querqy_rewrite} response processor).
     *
     * @param originalUserQuery The *unrewritten* user query {@code rewrittenExpandedQuery} was rewritten from - see
     *                          {@link QueryParsingController#buildFromRewrittenQuery} for why this must be preserved
     *                          and supplied alongside the rewritten model.
     */
    public Query buildFromRewrittenQuery(final QuerqyQueryBuilder queryBuilder, final QuerqyQuery<?> originalUserQuery,
                                         final ExpandedQuery rewrittenExpandedQuery, final QueryShardContext context)
            throws LuceneSearchEngineRequestAdapter.SyntaxException {

        final DismaxSearchEngineRequestAdapter requestAdapter =
                new DismaxSearchEngineRequestAdapter(queryBuilder, EMPTY_REWRITE_CHAIN, context, null);

        final QueryParsingController controller = new QueryParsingController(requestAdapter);
        final LuceneQueries queries = controller.buildFromRewrittenQuery(originalUserQuery, rewrittenExpandedQuery);

        return assembleQuery(queries);
    }

    private Query assembleQuery(final LuceneQueries queries) {

        if ((queries.querqyBoostQueries == null || queries.querqyBoostQueries.isEmpty())
                && (queries.filterQueries == null || queries.filterQueries.isEmpty())
                && queries.mainQuery instanceof BooleanQuery) {

            // TODO: we should do this when building the query
            final List<BooleanClause> clauses = ((BooleanQuery) queries.mainQuery).clauses();
            if (clauses.size() == 1) {
                final BooleanClause onlyClause = clauses.get(0);
                if (onlyClause.isScoring()) {
                    return onlyClause.query();
                }
            }
        }

        final BooleanQuery.Builder builder = new BooleanQuery.Builder();

        builder.add(queries.mainQuery, BooleanClause.Occur.MUST);
        if (queries.querqyBoostQueries != null) {
            for (final Query query : queries.querqyBoostQueries) {
                builder.add(query, BooleanClause.Occur.SHOULD);
            }
        }

        appendFilterQueries(queries, builder);

        return builder.build();
    }


    void appendFilterQueries(final LuceneQueries queries, final BooleanQuery.Builder builder) {

        if (queries.filterQueries != null) {

            for (final Query query : queries.filterQueries) {

                if (query instanceof BooleanQuery) {

                    final BooleanQuery bq = (BooleanQuery) query;

                    final List<BooleanClause> clauses = bq.clauses();
                    final int minimumNumberShouldMatch = bq.getMinimumNumberShouldMatch();

                    if (clauses.size() < 2 || clauses.size() <= minimumNumberShouldMatch ||
                            clauses.stream().allMatch(booleanClause ->
                                    BooleanClause.Occur.MUST_NOT.equals(booleanClause.occur()))) {

                        for (final BooleanClause clause : clauses) {
                            if (clause.occur() == BooleanClause.Occur.MUST_NOT) {
                                builder.add(clause.query(), BooleanClause.Occur.MUST_NOT);
                            } else {
                                builder.add(clause.query(), BooleanClause.Occur.FILTER);
                            }
                        }
                    } else {
                        builder.add(query, BooleanClause.Occur.FILTER);
                    }
                } else {
                    builder.add(query, BooleanClause.Occur.FILTER);
                }

            }
        }
    }

}