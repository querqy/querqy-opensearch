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

package querqy.opensearch.rewriterstore;

import org.opensearch.action.ActionRequest;
import org.opensearch.action.ActionRequestValidationException;
import org.opensearch.action.ValidateActions;
import org.opensearch.core.common.io.stream.StreamInput;
import org.opensearch.core.common.io.stream.StreamOutput;
import org.opensearch.secure_sm.AccessController;

import querqy.opensearch.OpenSearchRewriterFactory;

import java.io.IOException;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public class PutRewriterRequest extends ActionRequest {

    private final Map<String, Object> content;
    private final String rewriterId;

    public PutRewriterRequest(final StreamInput in) throws IOException {
        super(in);
        rewriterId = in.readString();
        content = in.readMap();
    }

    public PutRewriterRequest(final String rewriterId, final Map<String, Object> content) {
        super();
        this.rewriterId = rewriterId;
        this.content = content;
    }

    /**
     * Cheap, structural checks only: whether {@code class} names an allowed rewriter factory, the
     * {@code info_logging} sinks and the {@code revision}. OpenSearch calls this before the action filters, and with
     * them any permission checks, have run, so it must not do anything expensive. The rewriter's own configuration
     * is checked by {@link #validateRewriterConfiguration()}, which {@code TransportPutRewriterAction} calls once the
     * request has passed the action filters.
     */
    @Override
    @SuppressWarnings("unchecked")
    public ActionRequestValidationException validate() {

        try {
            OpenSearchRewriterFactory.loadInstance(rewriterId, content, "class");
        } catch (final Exception e) {
            return invalidClass(e);
        }

        final Map<String, Object> loggingConfig = (Map<String, Object>) content.get("info_logging");
        if (loggingConfig != null) {
            final Object sinksObj = loggingConfig.get("sinks");
            if (sinksObj != null) {
                if (sinksObj instanceof String) {
                    if (!sinksObj.equals("log4j")) {
                        final ActionRequestValidationException arve = new ActionRequestValidationException();
                        arve.addValidationError("Can only log to sink named 'log4j' but not to " + sinksObj);
                        return arve;
                    }
                } else if (sinksObj instanceof Collection) {
                    Collection<?> sinksCollection = (Collection<?>) sinksObj;
                    if (sinksCollection.size() > 0) {
                        if (sinksCollection.size() > 1 || !sinksCollection.iterator().next().equals("log4j")) {
                            final ActionRequestValidationException arve = new ActionRequestValidationException();
                            arve.addValidationError("Can only log to sink named 'log4j'");
                            return arve;
                        }
                    }
                }
            }
        }

        final Object revision = content.get(RewriterConfigMapping.PROP_REVISION);
        if (revision != null) {
            if (!(revision instanceof String)) {
                return ValidateActions.addValidationError("'" + RewriterConfigMapping.PROP_REVISION
                        + "' must be a string but was: " + revision.getClass().getSimpleName(), null);
            }
            if (((String) revision).trim().isEmpty()) {
                return ValidateActions.addValidationError("'" + RewriterConfigMapping.PROP_REVISION
                        + "' must not be empty", null);
            }
        }

        return null;
    }

    /**
     * Checks the rewriter's {@code config} with its factory's {@link OpenSearchRewriterFactory#validateConfiguration}.
     * This typically parses the full rule set, so it is not part of {@link #validate()}: {@code
     * TransportPutRewriterAction#doExecute} calls it after the action filters have run, before anything is written.
     *
     * @return The validation errors, or null if the configuration is valid
     */
    @SuppressWarnings("unchecked")
    public ActionRequestValidationException validateRewriterConfiguration() {

        final OpenSearchRewriterFactory osRewriterFactory;
        try {
            osRewriterFactory = OpenSearchRewriterFactory.loadInstance(rewriterId, content, "class");
        } catch (final Exception e) {
            return invalidClass(e);
        }

        final List<String> errors = AccessController.doPrivileged(
                () -> {

                    try {
                        final Map<String, Object> config = (Map<String, Object>) content.getOrDefault("config",
                                Collections.emptyMap());
                        return osRewriterFactory.validateConfiguration(config);

                    } catch (final Exception e) {
                        throw new RuntimeException(e);
                    }
                });

        if (errors != null && !errors.isEmpty()) {
            final ActionRequestValidationException arve = new ActionRequestValidationException();
            arve.addValidationErrors(errors);
            return arve;
        }

        return null;
    }

    private static ActionRequestValidationException invalidClass(final Exception e) {
        return ValidateActions.addValidationError("Invalid definition of rewriter 'class': " + e.getMessage(), null);
    }

    @Override
    public void writeTo(final StreamOutput out) throws IOException {
        super.writeTo(out);
        out.writeString(rewriterId);
        out.writeMap(content);
    }

    public String getRewriterId() {
        return rewriterId;
    }

    public Map<String, Object> getContent() {
        return content;
    }

}