version = 19

cloudstream {
    language = "hi"
    // All of these properties are optional, you can safely remove them

    description = "VegaMovies + RogMovies"
    authors = listOf("Akshat-Jain737")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1 // will be 3 if unspecified
    tvTypes = listOf(
        "TvSeries",
        "Movie",
        "AsianDrama",
        "Anime"
    )

    // After you push this to your own GitHub repo, replace with:
    // https://raw.githubusercontent.com/<you>/<repo>/master/VegaMovies/icon.jpg
    iconUrl = "https://github.com/SaurabhKaperwan/CSX/raw/refs/heads/master/VegaMovies/icon.jpg"
}

val generatedDomainsDir = layout.buildDirectory.dir("generated/source/domains/main/kotlin")

val generateDomainDefaults by tasks.registering {
    val readmeFile = rootProject.file("README.md")
    inputs.file(readmeFile)
    outputs.dir(generatedDomainsDir)

    doLast {
        val text = if (readmeFile.exists()) readmeFile.readText() else ""
        fun parseDomain(key: String, fallback: String): String {
            val regex = Regex("""\*\*$key:\*\*\s*(https?://[^\s<>]+)""", RegexOption.IGNORE_CASE)
            return regex.find(text)?.groupValues?.get(1)?.trimEnd('/') ?: fallback
        }
        val vegamovies = parseDomain("vegamovies", "https://vegamovies.latino")
        val rogmovies = parseDomain("rogmovies", "https://rogmovies.beauty")
        val outFile = generatedDomainsDir.get().file("com/vegalease/DomainDefaults.kt").asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(
            """
            package com.vegalease

            object DomainDefaults {
                const val VEGAMOVIES = "$vegamovies"
                const val ROGMOVIES = "$rogmovies"
            }
            """.trimIndent() + "\n"
        )
    }
}

android {
    sourceSets.getByName("main").kotlin.srcDir(generatedDomainsDir)
}

tasks.configureEach {
    if (name.startsWith("compile") && name.endsWith("Kotlin")) {
        dependsOn(generateDomainDefaults)
    }
}
