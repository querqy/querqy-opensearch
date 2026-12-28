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

package querqy.opensearch.rewriterstore;

import static querqy.opensearch.rewriterstore.Constants.QUERQY_INDEX_NAME;

import org.opensearch.action.ActionRequestValidationException;
import org.opensearch.plugins.Plugin;
import org.opensearch.test.OpenSearchSingleNodeTestCase;
import querqy.opensearch.DummyOpenSearchRewriterFactory;
import querqy.opensearch.QuerqyPlugin;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;

/**
 * The rewriter's own configuration is validated in {@code TransportPutRewriterAction#doExecute}, not in {@link
 * PutRewriterRequest#validate()}. An invalid configuration must still be rejected with the factory's validation
 * errors, before the store index is created or the rewriter is saved.
 */
public class PutRewriterConfigValidationIntegrationTest extends OpenSearchSingleNodeTestCase {

    @Override
    protected Collection<Class<? extends Plugin>> getPlugins() {
        return Collections.singleton(QuerqyPlugin.class);
    }

    public void testInvalidConfigIsRejectedBeforeTheStoreIndexIsCreated() {

        final ExecutionException e = expectThrows(ExecutionException.class,
                () -> client().execute(PutRewriterAction.INSTANCE, request("r1", "an error message")).get());
        assertValidationError(e, "an error message");

        assertFalse(client().admin().indices().prepareExists(QUERQY_INDEX_NAME).get().isExists());
    }

    public void testInvalidConfigIsNotSaved() throws Exception {

        client().execute(PutRewriterAction.INSTANCE, request("r1", null)).get();

        final ExecutionException e = expectThrows(ExecutionException.class,
                () -> client().execute(PutRewriterAction.INSTANCE, request("r2", "an error message")).get());
        assertValidationError(e, "an error message");

        assertTrue(client().prepareGet(QUERQY_INDEX_NAME, "r1").get().isExists());
        assertFalse(client().prepareGet(QUERQY_INDEX_NAME, "r2").get().isExists());
    }

    public void testInvalidConfigDoesNotOverwriteExistingRewriter() throws Exception {

        client().execute(PutRewriterAction.INSTANCE, request("r1", null)).get();
        final long versionBefore = client().prepareGet(QUERQY_INDEX_NAME, "r1").get().getVersion();

        final ExecutionException e = expectThrows(ExecutionException.class,
                () -> client().execute(PutRewriterAction.INSTANCE, request("r1", "an error message")).get());
        assertValidationError(e, "an error message");

        assertEquals(versionBefore, client().prepareGet(QUERQY_INDEX_NAME, "r1").get().getVersion());
    }

    private static PutRewriterRequest request(final String rewriterId, final String configError) {
        final Map<String, Object> content = new HashMap<>();
        content.put("class", DummyOpenSearchRewriterFactory.class.getName());
        final Map<String, Object> config = new HashMap<>();
        if (configError != null) {
            config.put("error", configError);
        }
        content.put("config", config);
        return new PutRewriterRequest(rewriterId, content);
    }

    private static void assertValidationError(final ExecutionException e, final String expectedError) {
        assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof ActionRequestValidationException);
        assertTrue(((ActionRequestValidationException) e.getCause()).validationErrors().contains(expectedError));
    }
}
