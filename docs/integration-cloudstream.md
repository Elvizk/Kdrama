# Integración CloudStream — KdramaV5 Provider

Cómo el addon consume la API del backend ListasKdrama (MyDramaList Vanced) y las APIs externas. Documentación espejo de `integration-cloudstream.md` del proyecto ListasKdrama.

---

## Categorías del provider (8, v509)

| Categoría | Fuente | Endpoint/Query |
|-----------|--------|----------------|
| Latest Kdrama | MyDramaList API (backend propio) | `GET https://mydramalist-vanced.onrender.com/api/kdramas/latest?page={p}&per_page=100` |
| Korean Drama - Recent | TMDB discover | `discover/tv?with_original_language=ko&with_genres=18&sort_by=first_air_date.desc&first_air_date.lte={TODAY}` |
| Korean Drama - Top Rated | TMDB discover | `discover/tv?with_original_language=ko&with_genres=18&sort_by=vote_average.desc&vote_count.gte=200` |
| Latest Cdrama | MyDramaList API (backend propio) | `GET https://mydramalist-vanced.onrender.com/api/cdrama/latest?page={p}&per_page=100` (singular; `/api/cdramas/latest` → 500) |
| Chinese Drama - Recent | TMDB discover | `discover/tv?with_original_language=zh&with_genres=18&sort_by=first_air_date.desc&first_air_date.lte={TODAY}` (+ sin BL: `without_keywords=...|289844|384569|365317`) |
| Chinese Drama - Top Rated | TMDB discover | `discover/tv?with_original_language=zh&with_genres=18&sort_by=vote_average.desc&vote_count.gte=200` |
| Korean Movies | MDbList | `mdblist/an-kah/popular-korean-movies/items/movie` |
| Chinese Movies | MDbList | `mdblist/thedeterminist8/chinese-movies/items/movie` (filtrado por `adult`) |

## Endpoint principal (Latest Kdrama)

```
GET https://mydramalist-vanced.onrender.com/api/kdramas/latest
```

Headers: `x-api-key: <clave>` (campo `mydramaApiKey` del provider).

Respuesta `results[]` (ver sección Architecture de AGENTS.md). El provider mapea:
- `tmdb_id` → `Data(id = tmdbId, type = "tv")`
- `name` → título
- `poster_path` → `https://image.tmdb.org/t/p/w342{path}`
- `mdl_rating` → `Score.from10(it)` (preferido); si falta o es inválido, fallback a `vote_average` del backend (`source=tmdb_only`, MDL caído)

`Latest Cdrama` comparte esta rama: la clave `latest-cdrama` cambia solo el path a `/api/cdrama/latest` (109 items). El item incluye además `category`, `vote_average` y `vote_count`; la ruta `/api/cdramas/latest` (plural) no existe y responde 500.

### Manejo de errores (código del provider)

| Código | Acción |
|--------|--------|
| `errorResp.error == true` | `throw ErrorLoadingException("$msg (retry in ${retry}s)")` |
| JSON inválido | `throw ErrorLoadingException("Invalid MyDramaList response")` |
| HTTP timeout | `app.get(..., timeout = 15L)` → 15s (NiceHttp usa segundos) |

### Timeouts (v513)

NiceHttp interpreta `timeout` en **segundos** (OkHttp call/connect/read/write). Presupuesto central en `CineStreamUtils.kt`:

| Constante | Valor | Uso |
|-----------|-------|-----|
| `GLOBAL_LINK_DEADLINE_MS` | 110 s | deadline de `loadLinks` (menor que los 120 s de CloudStream) |
| `PROVIDER_TIMEOUT_MS` | 20 s | cap por proveedor (`withTimeoutOrNull`, ms) |
| `MAX_PROVIDER_CONCURRENCY` | 16 | concurrencia efectiva de proveedores |
| `HTTP_TIMEOUT_BRIEF_SECONDS` | 4 s | llamadas no fatales, enc-dec por intento, redirects, mirrors F3 |
| `HTTP_TIMEOUT_MIRROR_SECONDS` | 5 s | cada base/mirror en F5/F6 |
| `HTTP_TIMEOUT_FAST_SECONDS` | 6 s | búsquedas y sondeos cortos |
| `HTTP_TIMEOUT_STANDARD_SECONDS` | 8 s | petición normal de proveedor y fetch de subtítulos |
| `HTTP_TIMEOUT_SLOW_SECONDS` | 10 s | JSON pesado / API de streams |

`SUBTITLE_PIPELINE_TIMEOUT_MS` = 15 s (ms) y `SUBTITLE_FETCH_TIMEOUT_SECONDS` = 8 s.

## MDbList (Movies)

Ruta en el provider: `request.data` empieza con `mdblist/` → parsea `username/listname/items/mediatype` y llama:
```
https://api.mdblist.com/lists/{username}/{listName}/items/{mediaType}?limit=50&offset={offset}&append_to_response=poster&apikey={key}
```
Paginación por `offset`. Poster incluido en respuesta (`item.poster`).

## Notas importantes

1. `Data(type = "tv")` en Latest Kdrama → TMDB episodes. MDbList `mediaType = "show"` se normaliza a `"tv"` en el bridge (lección 2)
2. `per_page=100` en Latest Kdrama (límite backend máx 100)
3. `poster_path` de TMDB: `https://image.tmdb.org/t/p/w342{path}`
4. Claves: `BuildConfig.TMDB_KEY`, `BuildConfig.MDBLIST_API_KEY`, `mydramaApiKey` (settings) — nunca hardcodeadas
