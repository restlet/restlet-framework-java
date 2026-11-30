/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.ext.mcp.internal;

import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpFeature;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.feature.McpAsyncCompletionHandler;
import io.modelcontextprotocol.modern.server.feature.McpAsyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpAsyncPromptRepository;
import io.modelcontextprotocol.modern.server.feature.McpAsyncResource;
import io.modelcontextprotocol.modern.server.feature.McpAsyncResourceRepository;
import io.modelcontextprotocol.modern.server.feature.McpAsyncResourceTemplate;
import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.McpAsyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.PromptsFeature;
import io.modelcontextprotocol.modern.server.feature.PromptsPage;
import io.modelcontextprotocol.modern.server.feature.ResourceTemplatesPage;
import io.modelcontextprotocol.modern.server.feature.ResourcesFeature;
import io.modelcontextprotocol.modern.server.feature.ResourcesPage;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.util.DefaultMcpUriTemplateManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.restlet.ext.mcp.McpCacheHint;
import org.restlet.ext.mcp.McpProtocol;
import org.restlet.ext.mcp.McpResource;
import org.restlet.ext.mcp.McpResourceTemplate;
import org.restlet.ext.mcp.McpTaskResult;
import org.restlet.ext.mcp.McpToolFilter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The features of the MCP server, built from the adapter's registrations, on the SDK's modern
 * types. Tool filters apply to every listed tool, with the adapter's request context. A name, URI
 * or URI template may only be registered once.
 */
public final class McpModernFeatures {
    private static final java.util.logging.Logger LOGGER =
            java.util.logging.Logger.getLogger(McpModernFeatures.class.getName());

    private McpModernFeatures() {}

    /**
     * The registrations of an adapter.
     *
     * @param tools The tools.
     * @param resources The resources.
     * @param resourceTemplates The resource templates.
     * @param prompts The prompts.
     * @param toolFilters The tool list filters.
     * @param tasks Whether the adapter serves {@code tasks/*}.
     * @param resourceSubscriptions Whether the adapter serves resource subscriptions.
     * @param cacheHints The cache hints of the listings, by method.
     */
    public record Registrations(
            List<McpAsyncTool> tools,
            List<McpResource> resources,
            List<McpResourceTemplate> resourceTemplates,
            List<McpAsyncPrompt> prompts,
            List<McpToolFilter> toolFilters,
            boolean tasks,
            boolean resourceSubscriptions,
            Map<String, McpCacheHint> cacheHints) {

        /** The hint of a listing, none by default. */
        private McpCacheHint hint(String method) {
            return cacheHints.getOrDefault(method, McpCacheHint.NONE);
        }
    }

    /**
     * Builds the features for registrations, one per kind present.
     *
     * @param registrations The adapter's registrations.
     * @return The features.
     * @throws IllegalArgumentException If a name, URI or URI template is registered twice.
     */
    public static List<McpFeature> of(Registrations registrations) {
        List<McpFeature> features = new ArrayList<>();
        if (!registrations.tools().isEmpty()) {
            features.add(ToolsFeature.ofAsync(new Tools(registrations)));
        }
        if (!registrations.resources().isEmpty() || !registrations.resourceTemplates().isEmpty()) {
            features.add(ResourcesFeature.ofAsync(new Resources(registrations)));
        }
        if (!registrations.prompts().isEmpty()) {
            features.add(PromptsFeature.ofAsync(new Prompts(registrations)));
        }
        return features;
    }

    /**
     * A tool whose task results only reach the clients declaring the Tasks extension, and only when
     * the adapter serves {@code tasks/*}: anything else is a bug, answered with an internal error.
     */
    private static McpAsyncTool guarded(McpAsyncTool tool, boolean tasks) {
        return McpAsyncTool.of(
                tool.definition(),
                tool.requiredCapabilities(),
                (ctx, request) ->
                        tool.handler()
                                .call(ctx, request)
                                .map(
                                        response ->
                                                response
                                                                instanceof
                                                                McpAsyncResponse.Result<
                                                                                McpSchema
                                                                                        .CallToolOutcome>
                                                                        result
                                                        ? McpAsyncResponse.result(
                                                                checked(
                                                                        ctx,
                                                                        result.result(),
                                                                        tasks))
                                                        : McpAsyncResponse.streaming(
                                                                notifier ->
                                                                        ((McpAsyncResponse
                                                                                                        .Streaming<
                                                                                                McpSchema
                                                                                                        .CallToolOutcome>)
                                                                                        response)
                                                                                .body()
                                                                                .run(notifier)
                                                                                .map(
                                                                                        outcome ->
                                                                                                checked(
                                                                                                        ctx,
                                                                                                        outcome,
                                                                                                        tasks)))));
    }

    /** The outcome, unless it is a task result the request may not get. */
    private static McpSchema.CallToolOutcome checked(
            McpRequestContext ctx, McpSchema.CallToolOutcome outcome, boolean tasks) {
        if (outcome instanceof McpTaskResult && !(tasks && McpTaskResult.isDeclared(ctx))) {
            LOGGER.warning(
                    "Tool "
                            + ctx.primitiveName()
                            + " returned a task "
                            + (tasks
                                    ? "to a client that did not declare the Tasks extension"
                                    : "without a task store to serve tasks/*"));
            throw new McpException(McpSchema.ErrorCodes.INTERNAL_ERROR, "Internal error");
        }
        return outcome;
    }

    /** The adapter's context of a request, or null when the transport gave none. */
    private static org.restlet.ext.mcp.McpRequestContext context(McpRequestContext ctx) {
        return ctx.transportContext().get(McpProtocol.CONTEXT_KEY)
                        instanceof org.restlet.ext.mcp.McpRequestContext context
                ? context
                : null;
    }

    /** The tools, indexed by name. */
    private static final class Tools implements McpAsyncToolRepository {
        private final Map<String, McpAsyncTool> byName = new LinkedHashMap<>();
        private final List<McpToolFilter> filters;
        private final McpCacheHint hint;

        private Tools(Registrations registrations) {
            this.filters = List.copyOf(registrations.toolFilters());
            McpCacheHint listed = registrations.hint("tools/list");
            // Filtered, the list depends on the request.
            this.hint =
                    filters.isEmpty()
                            ? listed
                            : new McpCacheHint(listed.ttlMs(), McpSchema.CacheScope.PRIVATE);
            for (McpAsyncTool registered : registrations.tools()) {
                McpAsyncTool tool = guarded(registered, registrations.tasks());
                if (byName.putIfAbsent(tool.definition().name(), tool) != null) {
                    throw new IllegalArgumentException(
                            "Duplicate MCP tool name: " + tool.definition().name());
                }
            }
        }

        @Override
        public Mono<ToolsPage> list(McpRequestContext ctx, String cursor) {
            org.restlet.ext.mcp.McpRequestContext context = context(ctx);
            return Flux.fromIterable(byName.values())
                    .map(McpAsyncTool::definition)
                    .filterWhen(
                            tool ->
                                    Flux.fromIterable(filters)
                                            .concatMap(
                                                    filter ->
                                                            filter.isVisible(context, tool)
                                                                    .defaultIfEmpty(Boolean.FALSE))
                                            .all(Boolean::booleanValue))
                    .collectList()
                    .map(tools -> new ToolsPage(tools, null, hint.ttlMs(), hint.scope()));
        }

        @Override
        public Mono<McpAsyncTool> find(McpRequestContext ctx, String name) {
            return Mono.justOrEmpty(byName.get(name));
        }
    }

    /** A URI template with its matcher and read handler. */
    private record Template(
            McpSchema.ResourceTemplate definition,
            DefaultMcpUriTemplateManager matcher,
            McpAsyncResource resource,
            McpAsyncCompletionHandler completionHandler) {}

    /**
     * The resources: exact URIs first, then templates, in registration order. Subscriptions are
     * supported unless the application turned them off: the adapter publishes resource updates
     * through its change feed.
     */
    private static final class Resources implements McpAsyncResourceRepository {
        private final List<McpSchema.Resource> listed = new ArrayList<>();
        private final Map<String, McpAsyncResource> byUri = new LinkedHashMap<>();
        private final List<Template> templates = new ArrayList<>();
        private final McpCacheHint listHint;
        private final McpCacheHint templatesHint;
        private final boolean subscriptions;

        private Resources(Registrations registrations) {
            this.subscriptions = registrations.resourceSubscriptions();
            this.listHint = registrations.hint("resources/list");
            this.templatesHint = registrations.hint("resources/templates/list");
            for (McpResource resource : registrations.resources()) {
                add(resource.definition(), resource.resource());
            }
            for (McpResourceTemplate template : registrations.resourceTemplates()) {
                add(template.definition(), template.resource(), template.completionHandler());
            }
        }

        private void add(McpSchema.Resource definition, McpAsyncResource resource) {
            if (byUri.putIfAbsent(definition.uri(), resource) != null) {
                throw new IllegalArgumentException(
                        "Duplicate MCP resource URI: " + definition.uri());
            }
            listed.add(definition);
        }

        private void add(
                McpSchema.ResourceTemplate definition,
                McpAsyncResource resource,
                McpAsyncCompletionHandler completionHandler) {
            for (Template template : templates) {
                if (template.definition().uriTemplate().equals(definition.uriTemplate())) {
                    throw new IllegalArgumentException(
                            "Duplicate MCP resource template: " + definition.uriTemplate());
                }
            }
            templates.add(
                    new Template(
                            definition,
                            new DefaultMcpUriTemplateManager(definition.uriTemplate()),
                            resource,
                            completionHandler));
        }

        @Override
        public Mono<ResourcesPage> list(McpRequestContext ctx, String cursor) {
            return Mono.just(
                    new ResourcesPage(
                            List.copyOf(listed), null, listHint.ttlMs(), listHint.scope()));
        }

        @Override
        public boolean supportsCompletion() {
            return templates.stream().anyMatch(template -> template.completionHandler() != null);
        }

        @Override
        public Mono<McpAsyncResourceTemplate> findTemplate(
                McpRequestContext ctx, String uriTemplate) {
            for (Template template : templates) {
                if (template.definition().uriTemplate().equals(uriTemplate)) {
                    McpAsyncResourceTemplate found =
                            McpAsyncResourceTemplate.of(template.definition());
                    return Mono.just(
                            template.completionHandler() == null
                                    ? found
                                    : found.withCompletionHandler(template.completionHandler()));
                }
            }
            return Mono.empty();
        }

        @Override
        public Mono<ResourceTemplatesPage> listTemplates(McpRequestContext ctx, String cursor) {
            return Mono.just(
                    new ResourceTemplatesPage(
                            templates.stream().map(Template::definition).toList(),
                            null,
                            templatesHint.ttlMs(),
                            templatesHint.scope()));
        }

        @Override
        public Mono<McpAsyncResource> find(McpRequestContext ctx, String uri) {
            McpAsyncResource exact = byUri.get(uri);
            if (exact != null) {
                return Mono.just(exact);
            }
            for (Template template : templates) {
                if (template.matcher().matches(uri)) {
                    return Mono.just(template.resource());
                }
            }
            return Mono.empty();
        }

        @Override
        public boolean supportsSubscribe() {
            return subscriptions;
        }
    }

    /** The prompts, indexed by name. */
    private static final class Prompts implements McpAsyncPromptRepository {
        private final Map<String, McpAsyncPrompt> byName = new LinkedHashMap<>();
        private final McpCacheHint hint;

        private Prompts(Registrations registrations) {
            this.hint = registrations.hint("prompts/list");
            for (McpAsyncPrompt prompt : registrations.prompts()) {
                add(prompt);
            }
        }

        private void add(McpAsyncPrompt prompt) {
            if (byName.putIfAbsent(prompt.definition().name(), prompt) != null) {
                throw new IllegalArgumentException(
                        "Duplicate MCP prompt name: " + prompt.definition().name());
            }
        }

        @Override
        public Mono<PromptsPage> list(McpRequestContext ctx, String cursor) {
            return Mono.just(
                    new PromptsPage(
                            byName.values().stream().map(McpAsyncPrompt::definition).toList(),
                            null,
                            hint.ttlMs(),
                            hint.scope()));
        }

        @Override
        public boolean supportsCompletion() {
            return byName.values().stream().anyMatch(prompt -> prompt.completionHandler() != null);
        }

        @Override
        public Mono<McpAsyncPrompt> find(McpRequestContext ctx, String name) {
            return Mono.justOrEmpty(byName.get(name));
        }
    }
}
