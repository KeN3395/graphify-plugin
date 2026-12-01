---
name: graphify
description: Use a project-local Graphify index for questions about code architecture, dependencies, call paths, and the impact of changing a symbol. Use when the user asks for Graphify or when the project's graph can narrow an architecture investigation.
---

<!-- graphify-plugin:project-skill -->

# Query the project graph

1. Read [the project Graphify instructions](@RULES_LINK@). They give the graph location and current scan scope. Start commands from the repository root.
2. Read the graph report for an overview. For a targeted question use `query`; use `path` for a connection between two nodes and `explain` for the neighbors of a node. If a local Graphify MCP server is already configured for this graph, its read tools can serve the same purpose.
3. Use the returned source paths to verify claims in the original code or documentation. Cite the source. Treat inferred edges and stale graph data as leads.
4. If the graph is unavailable, inspect the source directly and say so if it affects the answer. Graphify commands use the project index from the linked instructions. When consulting the upstream reference, adapt its default output path and commands to the installed engine. Refreshing the index, installing hooks, and sending documents to a provider require a separate user request.
