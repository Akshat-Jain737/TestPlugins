package com.vegalease

// Static MOVIE / SERIES cards shown on detail pages instead of the real
// artwork, so opening a title costs no image request.
//
// These were first tried as inline `data:` URIs, which would have cost nothing
// at all -- but Coil 3, CloudStream's image loader, does not decode them and
// the headers rendered blank. Hosting them is the working alternative: the URL
// is identical for every title, so Coil fetches each one once and serves it
// from its disk cache on every page after that.
//
// Two aspect ratios because CloudStream uses two slots: posterUrl is the 2:3
// card, backgroundPosterUrl the 16:9 header. One image in both would be
// cropped or letterboxed in whichever slot it did not match.
//
// Source files live in assets/ in this repo. Flat black with white Impact
// glyphs in a 2-colour palette PNG, so all four together are under 7 KB.
private const val PLACEHOLDER_BASE =
    "https://raw.githubusercontent.com/Akshat-Jain737/TestPlugins/master/assets"

const val MOVIE_POSTER = "$PLACEHOLDER_BASE/movie_poster.png"
const val MOVIE_BACKDROP = "$PLACEHOLDER_BASE/movie_backdrop.png"
const val SERIES_POSTER = "$PLACEHOLDER_BASE/series_poster.png"
const val SERIES_BACKDROP = "$PLACEHOLDER_BASE/series_backdrop.png"
