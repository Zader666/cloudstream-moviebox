version = 5

cloudstream {
    description = "MovieBox (moviebox26.com) - Film, Series, Anime, dan Drama Asia"
    authors = listOf("MovieBoxRepo")

    /**
     * Status int:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     */
    status = 1

    tvTypes = listOf(
        "Movie",
        "TvSeries",
        "Anime",
        "AsianDrama"
    )

    language = "en"
    iconUrl = "https://h5-static.aoneroom.com/oneroomStatic/public/pwa/pwa1-512x512.png"
}
