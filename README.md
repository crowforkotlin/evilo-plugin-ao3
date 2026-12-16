# evilo-plugin-ao3

Archive of Our Own (AO3) novel reader plugin for [evilo](https://github.com/crowforkotlin/evilo).

## Features

- Browse recent AO3 works (`/works`)
- Search works with provider filters (Sort By, Rating, Language, Complete Works Only)
- Rich work metadata (fandoms, relationships, characters, tags, summary, words, chapters, kudos, hits)
- Multi-chapter navigation via `/works/{id}/navigate` and single-chapter fallback
- Clean novel text formatting with author beginning/end notes, scene breaks, and HTML entity decoding
- Automatic mirror failover (`archiveofourown.org`, `archive.transformativeworks.org`, `archiveofourown.gay`, `ao3.org`)

## Build & Test

```sh
./gradlew :evilo-plugin-ao3-core:jvmTest
./gradlew :evilo-plugin-ao3-core:wasmWasiNodeTest
./gradlew :evilo-plugin-ao3:compileKotlinWasmWasi
```
