## Version 2.0.os3.10.1 Release Notes
Compatible with OpenSearch Version 3.10.1

All changes below are relative to the 1.2.x releases. Compared with 2.0.os3.9.0, this release changes nothing except
that it is built for OpenSearch 3.10.1.

### Breaking Changes
* **The rewriter index was renamed from `.opensearch-querqy` to `opensearch-querqy-store`**
  ([#208](https://github.com/querqy/querqy-opensearch/issues/208)). The leading dot made the index look like a system
  index, which it never was. **Existing rewriter configurations are not migrated**: after upgrading, save all your
  rewriters again - via the REST API (`PUT /_plugins/_querqy/rewriter/{id}`) or the
  config CLI - and then delete the old `.opensearch-querqy` index. As long as the old index exists, the plugin logs
  a warning on the elected cluster manager and the config CLI prints one too. If you restrict index access (e.g.
  with fine-grained access control), grant your roles access to `opensearch-querqy-store` instead of
  `.opensearch-querqy`.

### Features
* The CommonRules rewriter accepts a new, case-insensitive `boostMethod` config option (`ADDITIVE` - the default and
  previous behaviour - or `MULTIPLICATIVE`)
  ([#25](https://github.com/querqy/querqy-opensearch/issues/25)).
* Querqy can now also run in a search pipeline: the `querqy_rewrite` request/response processor pair rewrites the
  `querqy` query once, on the coordinating node, before the request is sent to the shards. This lets Querqy's
  filter queries reach every leg of a `hybrid` (neural search) query, and the response processor returns Common
  Rules `DECORATE` output and info logging in the search response under `ext.querqy`. Info logging to log4j works
  in the pipeline, too. See [Running Querqy from a search pipeline](../README.md#running-querqy-from-a-search-pipeline-coordinator-side-rewriting) in the README.

### Changes
* Built for OpenSearch 3.10.1 (Lucene 10.6.0)
  ([#246](https://github.com/querqy/querqy-opensearch/pull/246)).
* The jars bundled in the `opensearch-querqy-core` plugin zip no longer contain Maven `pom.xml` / `pom.properties`
  files, which Amazon OpenSearch Service's plugin validation may reject.

### Bug Fixes
* A raw query in a rule (e.g. Common Rules `FILTER: * {"wildcard": {...}}`) is now rewritten against the shard
  before it is turned into a Lucene query, as OpenSearch does for any query in a search request. Previously a raw
  query that needs that rewrite - for instance a `wildcard` on a field the index doesn't map - failed the whole
  search with "Rewrite first" instead of matching nothing.
