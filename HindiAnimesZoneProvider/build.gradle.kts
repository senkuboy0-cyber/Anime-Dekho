version = 4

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

// no external dependencies: the local range proxy is a self-contained
// raw-socket HTTP/1.1 server written in plain Kotlin (see GDriveRangeProxy.kt).
