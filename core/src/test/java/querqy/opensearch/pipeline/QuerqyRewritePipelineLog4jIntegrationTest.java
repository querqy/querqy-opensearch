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

package querqy.opensearch.pipeline;

import static querqy.opensearch.rewriterstore.Constants.QUERQY_INDEX_NAME;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.AppenderRef;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.opensearch.action.search.DeleteSearchPipelineRequest;
import org.opensearch.action.search.PutSearchPipelineRequest;
import org.opensearch.action.search.SearchRequest;
import org.opensearch.action.search.SearchResponse;
import org.opensearch.action.support.WriteRequest;
import org.opensearch.core.common.bytes.BytesArray;
import org.opensearch.core.xcontent.MediaTypeRegistry;
import org.opensearch.index.IndexNotFoundException;
import org.opensearch.plugins.Plugin;
import org.opensearch.search.SearchExtBuilder;
import org.opensearch.test.OpenSearchSingleNodeTestCase;
import querqy.opensearch.QuerqyCorePlugin;
import querqy.opensearch.QuerqyProcessor;
import querqy.opensearch.infologging.ListAppender;
import querqy.opensearch.infologging.Log4jSink;
import querqy.opensearch.infologging.LogPayloadType;
import querqy.opensearch.query.InfoLoggingSpec;
import querqy.opensearch.query.MatchingQuery;
import querqy.opensearch.query.QuerqyQueryBuilder;
import querqy.opensearch.query.Rewriter;
import querqy.opensearch.rewriterstore.QuerqyIndexManager;
import querqy.opensearch.rewriterstore.RewriterConfigMapping;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@code info_logging} to log4j ({@link Log4jSink}) for queries rewritten by the {@code querqy_rewrite} search
 * pipeline request processor: same switches (the query's {@code info_logging} type/id, the rewriter's {@code sinks:
 * log4j}) and same log message as the classic per-shard path, and independent of the response processor's {@code
 * ext.querqy} output.
 */
public class QuerqyRewritePipelineLog4jIntegrationTest extends OpenSearchSingleNodeTestCase {

    private static final String INDEX_NAME = "querqy_rewrite_log4j_test_index";
    private static final String PIPELINE_ID = "querqy_rewrite_log4j_test_pipeline";
    private static final String REQUEST_PROCESSOR_ONLY = "{\"request_processors\": [ { \"querqy_rewrite\": {} } ]}";
    private static final String WITH_VERBOSE_RESPONSE_PROCESSOR = "{"
            + "\"request_processors\": [ { \"querqy_rewrite\": {} } ],"
            + "\"response_processors\": [ { \"querqy_rewrite\": { \"info_logging\": { \"type\": \"detail\" } } } ]"
            + "}";

    private static ListAppender APPENDER;

    @Override
    protected Collection<Class<? extends Plugin>> getPlugins() {
        return Collections.singleton(QuerqyCorePlugin.class);
    }

    @BeforeClass
    public static void addAppender() {
        final LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
        final Configuration config = ctx.getConfiguration();
        APPENDER = new ListAppender("list");
        APPENDER.start();
        config.addAppender(APPENDER);
        final AppenderRef[] refs = new AppenderRef[] {AppenderRef.createAppenderRef("list", null, null)};
        final LoggerConfig loggerConfig = LoggerConfig.createLogger(false, Level.INFO, Log4jSink.class.getName(),
                "true", refs, null, config, null);
        loggerConfig.addAppender(APPENDER, null, null);
        config.addLogger(Log4jSink.class.getName(), loggerConfig);
        ctx.updateLoggers();
    }

    @AfterClass
    public static void removeAppender() {
        final LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
        ctx.getConfiguration().removeLogger(Log4jSink.class.getName());
        ctx.updateLoggers();
    }

    @Before
    public void clearAppender() {
        APPENDER.clear();
    }

    @After
    public void cleanUp() {
        APPENDER.clear();
        try {
            client().admin().indices().prepareDelete(QUERQY_INDEX_NAME).get();
        } catch (final IndexNotFoundException e) {
            // Ignore
        }
        try {
            client().admin().cluster().deleteSearchPipeline(new DeleteSearchPipelineRequest(PIPELINE_ID)).get();
        } catch (final Exception e) {
            // Ignore - not every test creates the pipeline
        }
    }

    public void testDetailWithIdIsLoggedLikeTheClassicPathWithoutAResponseProcessor() throws Exception {

        setUpIndices();
        final String rewriterId = rewriterId("1");
        writeCommonRulesRewriter(rewriterId, "k =>\nSYNONYM: c\n@_log: \"msg1\"", true);
        putPipeline(REQUEST_PROCESSOR_ONLY);

        final SearchResponse classic = search(query(LogPayloadType.DETAIL, "query-detail", rewriterId), null);
        final LogEvent classicEvent = singleEvent();
        APPENDER.clear();

        final SearchResponse pipeline = search(query(LogPayloadType.DETAIL, "query-detail", rewriterId), PIPELINE_ID);
        final LogEvent pipelineEvent = singleEvent();

        assertEquals(2L, pipeline.getHits().getTotalHits().value());
        assertEquals(classic.getHits().getTotalHits().value(), pipeline.getHits().getTotalHits().value());

        assertEquals("{\"id\":\"query-detail\",\"msg\":{\"" + rewriterId + "\":[[{\"message\":\"msg1\",\"match\":"
                        + "{\"term\":\"k\",\"type\":\"exact\"},\"instructions\":"
                        + "[{\"type\":\"synonym\",\"value\":\"c\"}]}]]}}",
                pipelineEvent.getMessage().getFormattedMessage());
        assertEquals(Log4jSink.MARKER_QUERQY_REWRITER_DETAIL, pipelineEvent.getMarker());

        assertEquals("The pipeline must log exactly what the classic per-shard path logs",
                classicEvent.getMessage().getFormattedMessage(), pipelineEvent.getMessage().getFormattedMessage());
        assertEquals(classicEvent.getMarker(), pipelineEvent.getMarker());

        assertTrue("Without a response processor there is no ext.querqy output",
                pipeline.getInternalResponse().getSearchExtBuilders().isEmpty());
    }

    public void testRewriterIdPayloadWithId() throws Exception {

        setUpIndices();
        final String rewriterId = rewriterId("1");
        writeCommonRulesRewriter(rewriterId, "k =>\nSYNONYM: c\n@_log: \"msg1\"", true);
        putPipeline(REQUEST_PROCESSOR_ONLY);

        search(query(LogPayloadType.REWRITER_ID, "query-ids", rewriterId), PIPELINE_ID);

        final LogEvent event = singleEvent();
        assertEquals("{\"id\":\"query-ids\",\"msg\":[\"" + rewriterId + "\"]}",
                event.getMessage().getFormattedMessage());
        assertEquals(Log4jSink.MARKER_QUERQY_REWRITER_ID, event.getMarker());
    }

    public void testOnlyRewritersWithALog4jSinkAreLogged() throws Exception {

        setUpIndices();
        final String withSink = rewriterId("with_sink");
        final String withoutSink = rewriterId("without_sink");
        writeCommonRulesRewriter(withSink, "k =>\nSYNONYM: c\n@_log: \"msg1\"", true);
        writeCommonRulesRewriter(withoutSink, "k =>\nSYNONYM: d\n@_log: \"msg2\"", false);
        putPipeline(REQUEST_PROCESSOR_ONLY);

        search(query(LogPayloadType.REWRITER_ID, null, withSink, withoutSink), PIPELINE_ID);

        assertEquals("{\"msg\":[\"" + withSink + "\"]}", singleEvent().getMessage().getFormattedMessage());
    }

    public void testNothingIsLoggedForARewriterWithoutALog4jSink() throws Exception {

        setUpIndices();
        final String rewriterId = rewriterId("1");
        writeCommonRulesRewriter(rewriterId, "k =>\nSYNONYM: c\n@_log: \"msg1\"", false);
        putPipeline(REQUEST_PROCESSOR_ONLY);

        search(query(LogPayloadType.DETAIL, "query-detail", rewriterId), PIPELINE_ID);

        assertTrue(APPENDER.getEvents().isEmpty());
    }

    public void testResponseProcessorDefaultDoesNotEnableLog4jButBothOutputsCombine() throws Exception {

        setUpIndices();
        final String rewriterId = rewriterId("1");
        writeCommonRulesRewriter(rewriterId, "k =>\nSYNONYM: c\n@_log: \"msg1\"", true);
        putPipeline(WITH_VERBOSE_RESPONSE_PROCESSOR);

        // no info_logging on the query: the response processor's default puts the log into the response only
        final SearchResponse responseOnly = search(query(null, null, rewriterId), PIPELINE_ID);
        assertNotNull(getQuerqyExt(responseOnly).getPayload().get("rewriteChain"));
        assertTrue("The response processor's pipeline-level default must not turn on log4j output",
                APPENDER.getEvents().isEmpty());

        // info_logging on the query: both outputs
        final SearchResponse both = search(query(LogPayloadType.DETAIL, "query-detail", rewriterId), PIPELINE_ID);
        assertNotNull(getQuerqyExt(both).getPayload().get("rewriteChain"));
        final LogEvent event = singleEvent();
        assertTrue(event.getMessage().getFormattedMessage().startsWith("{\"id\":\"query-detail\",\"msg\":{\""
                + rewriterId + "\":"));
        assertEquals(Log4jSink.MARKER_QUERQY_REWRITER_DETAIL, event.getMarker());
    }

    private static LogEvent singleEvent() {
        final List<LogEvent> events = APPENDER.getEvents();
        assertNotNull(events);
        assertEquals(events.stream().map(e -> e.getMessage().getFormattedMessage()).collect(Collectors.joining("\n")),
                1, events.size());
        return events.get(0);
    }

    private static QuerqyExtBuilder getQuerqyExt(final SearchResponse response) {
        final List<SearchExtBuilder> extBuilders = response.getInternalResponse().getSearchExtBuilders();
        assertEquals(1, extBuilders.size());
        assertTrue(extBuilders.get(0) instanceof QuerqyExtBuilder);
        return (QuerqyExtBuilder) extBuilders.get(0);
    }

    /**
     * Unique per test method: rewriters are cached by id, and methods run in a randomized order (see
     * {@code QuerqyRewriteEndToEndIntegrationTest#rewriterId}).
     */
    private String rewriterId(final String suffix) {
        return "log4j_" + getTestName() + "_" + suffix;
    }

    private QuerqyQueryBuilder query(final LogPayloadType payloadType, final String id, final String... rewriterIds) {
        final QuerqyQueryBuilder query = new QuerqyQueryBuilder(getInstanceFromNode(QuerqyProcessor.class));
        query.setRewriters(Arrays.stream(rewriterIds).map(Rewriter::new).collect(Collectors.toList()));
        query.setMatchingQuery(new MatchingQuery("a k"));
        query.setQueryFieldsAndBoostings(Arrays.asList("field1", "field2"));
        query.setMinimumShouldMatch("1");
        if (payloadType != null) {
            query.setInfoLoggingSpec(new InfoLoggingSpec(payloadType, id));
        }
        return query;
    }

    private SearchResponse search(final QuerqyQueryBuilder query, final String pipelineId) throws Exception {
        final SearchRequest request = client().prepareSearch(INDEX_NAME).setQuery(query).request();
        if (pipelineId != null) {
            request.pipeline(pipelineId);
        }
        return client().search(request).get();
    }

    private void putPipeline(final String json) throws Exception {
        client().admin().cluster().putSearchPipeline(
                new PutSearchPipelineRequest(PIPELINE_ID, new BytesArray(json), MediaTypeRegistry.JSON)).get();
    }

    private void setUpIndices() {
        client().admin().indices().prepareCreate(QUERQY_INDEX_NAME)
                .setMapping(QuerqyIndexManager.readMappingResource()).get();
        client().admin().indices().prepareCreate(INDEX_NAME).get();
        index("1", "field1", "a");
        index("2", "field1", "b", "field2", "c");
        index("3", "field1", "x", "field2", "y");
        client().admin().indices().prepareRefresh(INDEX_NAME).get();
    }

    private void index(final String id, final String... fieldsAndValues) {
        final Map<String, Object> source = new HashMap<>();
        for (int i = 0; i < fieldsAndValues.length; i += 2) {
            source.put(fieldsAndValues[i], fieldsAndValues[i + 1]);
        }
        client().prepareIndex(INDEX_NAME).setId(id).setSource(source).get();
    }

    private void writeCommonRulesRewriter(final String rewriterId, final String rules, final boolean log4jSink)
            throws IOException {

        final Map<String, Object> content = new HashMap<>();
        content.put("class", querqy.opensearch.rewriter.SimpleCommonRulesRewriterFactory.class.getName());
        if (log4jSink) {
            content.put("info_logging", Collections.singletonMap("sinks", "log4j"));
        }
        final Map<String, Object> config = new HashMap<>();
        config.put("rules", rules);
        config.put("ignoreCase", true);
        config.put("querqyParser", querqy.rewriter.commonrules.WhiteSpaceQuerqyParserFactory.class.getName());
        content.put("config", config);

        client().prepareIndex(QUERQY_INDEX_NAME).setId(rewriterId)
                .setSource(RewriterConfigMapping.toLuceneSource(content, System.currentTimeMillis()))
                .setRefreshPolicy(WriteRequest.RefreshPolicy.IMMEDIATE)
                .get();
    }
}
