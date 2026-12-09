/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Copyright 2026 Querqy for OpenSearch Contributors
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

import static querqy.opensearch.rewriterstore.Constants.QUERQY_INDEX_NAME;

import org.junit.After;
import org.opensearch.action.search.SearchRequestBuilder;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.action.support.WriteRequest;
import org.opensearch.index.IndexNotFoundException;
import org.opensearch.plugins.Plugin;
import org.opensearch.test.OpenSearchSingleNodeTestCase;
import querqy.opensearch.query.MatchingQuery;
import querqy.opensearch.query.QuerqyQueryBuilder;
import querqy.opensearch.query.Rewriter;
import querqy.opensearch.rewriterstore.QuerqyIndexManager;
import querqy.opensearch.rewriterstore.RewriterConfigMapping;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * A raw query in a rule (e.g. Common Rules {@code FILTER: * {"wildcard": ...}}) is a query string OpenSearch never
 * sees as part of the search request, so it isn't covered by OpenSearch's own rewrite phase. It must still behave like
 * the same query sent directly: some query builders - {@code wildcard} on an unmapped field, for instance - only work
 * after {@code Rewriteable.rewrite(...)} and throw {@code IllegalStateException("Rewrite first")} from {@code
 * toQuery(...)} otherwise.
 */
public class RawQueryRewriteIntegrationTest extends OpenSearchSingleNodeTestCase {

    private static final String INDEX_NAME = "raw_query_rewrite_test_index";
    private static final String REWRITER_ID = "raw_query_rewrite_test_rewriter";

    @Override
    protected Collection<Class<? extends Plugin>> getPlugins() {
        return Collections.singleton(QuerqyCorePlugin.class);
    }

    @After
    public void deleteRewriterIndex() {
        try {
            client().admin().indices().prepareDelete(QUERQY_INDEX_NAME).get();
        } catch (final IndexNotFoundException e) {
            // Ignore
        }
    }

    public void testBoostOnUnmappedFieldLeavesResultsUnchanged() throws Exception {
        prepare("b =>\nDOWN(100): * {\"wildcard\": {\"unmapped_field\": \"x*\"}}");
        assertEquals(2L, searchB().getHits().getTotalHits().value());
    }

    public void testFilterOnUnmappedFieldMatchesNothing() throws Exception {
        prepare("b =>\nFILTER: * {\"wildcard\": {\"unmapped_field\": \"x*\"}}");
        assertEquals(0L, searchB().getHits().getTotalHits().value());
    }

    public void testFilterOnMappedFieldStillApplies() throws Exception {
        prepare("b =>\nFILTER: * {\"wildcard\": {\"field1\": \"c*\"}}");
        assertEquals(1L, searchB().getHits().getTotalHits().value());
    }

    private void prepare(final String rules) throws Exception {
        client().admin().indices().prepareCreate(QUERQY_INDEX_NAME)
                .setMapping(QuerqyIndexManager.readMappingResource()).get();
        writeCommonRulesRewriter(rules);
        indexTestDocs();
    }

    private SearchResponse searchB() throws Exception {
        final QuerqyQueryBuilder query = new QuerqyQueryBuilder(getInstanceFromNode(QuerqyProcessor.class));
        query.setRewriters(Collections.singletonList(new Rewriter(REWRITER_ID)));
        query.setMatchingQuery(new MatchingQuery("b"));
        query.setQueryFieldsAndBoostings(Collections.singletonList("field1"));

        final SearchRequestBuilder searchRequestBuilder = client().prepareSearch(INDEX_NAME);
        searchRequestBuilder.setQuery(query);
        return client().search(searchRequestBuilder.request()).get();
    }

    private void writeCommonRulesRewriter(final String rules) throws Exception {
        final Map<String, Object> content = new HashMap<>();
        content.put("class", querqy.opensearch.rewriter.SimpleCommonRulesRewriterFactory.class.getName());
        final Map<String, Object> config = new HashMap<>();
        config.put("rules", rules);
        config.put("querqyParser", querqy.rewriter.commonrules.WhiteSpaceQuerqyParserFactory.class.getName());
        content.put("config", config);

        client().prepareIndex(QUERQY_INDEX_NAME).setId(REWRITER_ID)
                .setSource(RewriterConfigMapping.toLuceneSource(content, System.currentTimeMillis()))
                .setRefreshPolicy(WriteRequest.RefreshPolicy.IMMEDIATE)
                .get();
    }

    private void indexTestDocs() {
        client().admin().indices().prepareCreate(INDEX_NAME).get();
        client().prepareIndex(INDEX_NAME).setRefreshPolicy(WriteRequest.RefreshPolicy.IMMEDIATE)
                .setSource(Collections.singletonMap("field1", "a b")).get();
        client().prepareIndex(INDEX_NAME).setRefreshPolicy(WriteRequest.RefreshPolicy.IMMEDIATE)
                .setSource(Collections.singletonMap("field1", "b c")).get();
    }
}
