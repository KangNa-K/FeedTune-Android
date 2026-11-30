package cc.feedtune.android.settings

object ShareText {
    fun render(template: String, title: String, author: String, type: String, link: String): String {
        val values = mapOf("title" to title, "author" to author, "type" to type, "link" to link)
        // Empty optional lines disappear; literal user text remains intact.
        return template.lines().mapNotNull { line ->
            val names = Regex("\\{(title|author|type|link)\\}").findAll(line).map { it.groupValues[1] }.toList()
            if (names.isNotEmpty() && names.all { values[it].isNullOrBlank() }) null else
                Regex("\\{(title|author|type|link)\\}").replace(line) { values[it.groupValues[1]].orEmpty() }.trimEnd()
        }.joinToString("\n").trim()
    }
}
