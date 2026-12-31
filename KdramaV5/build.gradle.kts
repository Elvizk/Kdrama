import org.jetbrains.kotlin.konan.properties.Properties
import java.io.FileInputStream

val pluginVersion = 513

version = pluginVersion

cloudstream {
    language = "en"
    description = "Korean and Chinese Drama streaming plugin for CloudStream"
    authors = listOf("Elvizk")
    status = 1
    tvTypes = listOf(
        "TvSeries",
        "Movie",
        "AsianDrama"
    )

    iconUrl = "https://github.com/SaurabhKaperwan/CSX/raw/refs/heads/master/CineStream/icon.png"
}

android {
    buildFeatures.buildConfig = true
    defaultConfig {
        buildConfigField("int", "PLUGIN_VERSION", pluginVersion.toString())
        try {
            val properties = Properties()
            properties.load(FileInputStream(project.rootProject.file("local.properties")))
            buildConfigField("String", "TMDB_KEY", "\"${properties.getProperty("TMDB_KEY", "")}\"")
            buildConfigField("String", "TRAKT_CLIENT_ID", "\"${properties.getProperty("TRAKT_CLIENT_ID", "")}\"")
            buildConfigField("String", "CC_COOKIE", "\"${properties.getProperty("CC_COOKIE", "")}\"")
            buildConfigField("String", "MDBLIST_API_KEY", "\"${properties.getProperty("MDBLIST_API_KEY", "")}\"")
        } catch (_: Exception) {
            buildConfigField("String", "TMDB_KEY", "\"\"")
            buildConfigField("String", "TRAKT_CLIENT_ID", "\"\"")
            buildConfigField("String", "CC_COOKIE", "\"\"")
            buildConfigField("String", "MDBLIST_API_KEY", "\"\"")
        }
    }
}
