version = 2

cloudstream {
    language = "hi"
    authors = listOf("senkuboy0-cyber")
    description = "HindiAnimesZone: multi-audio anime, series, movies and Hindi fan-dubs with GDFlix, FilePress, GDShare and PixelDrain download servers."
    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1
    tvTypes = listOf(
        "Movie",
        "TvSeries",
        "Anime",
        "AnimeMovie",
        "Cartoon"
    )

    iconUrl = "https://t3.gstatic.com/faviconV2?client=SOCIAL&type=FAVICON&fallback_opts=TYPE,SIZE,URL&url=https://hindianimeszone.com/&size=128"
}

dependencies {
    // local range proxy for Range-less googleusercontent instant download urls
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
