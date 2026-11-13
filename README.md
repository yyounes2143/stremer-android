# Streamer Android

A native Android streaming app built with **Kotlin**, **Jetpack Compose**, **Material Design 3**, and **Jetpack Media3 (ExoPlayer)** — rewritten from the Streamer iOS/tvOS feature specification.

## Features

- **Home & Dynamic Stremio Catalogs**: Browse Popular Movies, Popular TV Shows, Continue Watching, and custom catalogs from installed Stremio addons (pre-configured with Cinemeta v3).
- **Global Search**: Concurrent search across Cinemeta and all search-capable Stremio addons, filterable by Movies and TV Shows.
- **Media Details & Episodes**: Synopsis, ratings, genres, cast, season/episode selector, and live stream resolution.
- **Stremio Addon Manager**: Install custom Stremio addons via `https://` or `stremio://` manifest URLs, toggle addons on/off, or quick-install tested streaming and catalog addons (Torrentio, MediaFusion, Jackettio, Comet, KnightCrawler, Easynews, Cyberflix, Anime Kitsu, TMDB, OpenSubtitles v3).
- **Universal Resolvers (Debrid)**: Configure and verify API keys for Real-Debrid, AllDebrid, Premiumize, DebridLink, Offcloud, Orionoid, and Easynews with built-in setup guides.
- **Media3 Video Player & External Players**: Built-in ExoPlayer supporting HLS/DASH/MP4/MKV, seek ±10s, playback speed, aspect ratio toggle, multi-language subtitle track selection (via OpenSubtitles/Stremio subtitle addons), watch progress persistence, plus handoff to external players (VLC, MX Player, MPV) and Cast/Share.
- **Library & Trakt Sync**: Persistent Room-backed Favorites and Watch History, plus Trakt watchlist syncing.
