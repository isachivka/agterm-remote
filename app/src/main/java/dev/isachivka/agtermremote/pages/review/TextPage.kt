// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: the review core".
package dev.isachivka.agtermremote.pages.review

object TextPage {
    /** The highlight.js language by file name (`TextPage.grammar(forFile:)`); null: show it without highlighting. */
    fun grammar(path: String): String? = GRAMMARS[ext(path)] ?: BY_NAME[path.substringAfterLast('/')]

    private val GRAMMARS = mapOf(
        "swift" to "swift", "go" to "go", "python" to "py pyi pyw", "ruby" to "rb gemspec podspec", "rust" to "rs",
        "javascript" to "js mjs cjs jsx", "typescript" to "ts tsx mts cts", "c" to "c h", "cpp" to "cc cpp cxx hpp hh hxx c++ h++", "objectivec" to "m mm",
        "java" to "java", "kotlin" to "kt kts", "csharp" to "cs", "php" to "php", "perl" to "pl pm",
        "lua" to "lua", "r" to "r", "sql" to "sql", "css" to "css", "scss" to "scss",
        "less" to "less", "graphql" to "graphql gql", "bash" to "sh bash zsh", "json" to "json jsonc jsonl ndjson", "yaml" to "yaml yml",
        "ini" to "toml ini cfg conf", "xml" to "xml plist", "makefile" to "mk mak", "vbnet" to "vb", "wasm" to "wat",
    ).flatMap { (language, extensions) -> extensions.split(' ').map { it to language } }.toMap()
    private val BY_NAME = mapOf("Makefile" to "makefile", "GNUmakefile" to "makefile", ".bashrc" to "bash", ".zshrc" to "bash", ".profile" to "bash", ".bash_profile" to "bash", ".zprofile" to "bash", ".gitconfig" to "ini", ".editorconfig" to "ini")

    private fun ext(path: String) = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
}
