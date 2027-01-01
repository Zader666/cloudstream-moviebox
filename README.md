# MovieBox CloudStream Repository

Repository ekstensi **CloudStream 3** untuk [moviebox26.com](https://moviebox26.com/).

## Daftar Ekstensi

| Plugin | Tipe Konten | Bahasa | Status |
| --- | --- | --- | --- |
| **MovieBox** | Movie, TvSeries, Anime, AsianDrama | Multi-bahasa (UI `en`, subtitle multi-bahasa termasuk Indonesia) | Active |

## Cara Menambahkan Repository ke CloudStream

1. Buka aplikasi **CloudStream 3**.
2. Masuk ke **Settings → Extensions → Add Repository**.
3. Masukkan URL `repo.json` repository ini:
   ```text
   https://raw.githubusercontent.com/OWNER/REPO/builds/repo.json
   ```
   *(Ganti `OWNER/REPO` dengan username dan nama repository GitHub kamu.)*
4. Beri nama repository (misalnya `MovieBox`) lalu tekan **Add**.
5. Buka repository tersebut dan pasang ekstensi **MovieBox**.

## Cara Kerja Build Otomatis

Setiap push ke branch `main` atau `master` akan memicu GitHub Actions ([`.github/workflows/build.yml`](.github/workflows/build.yml)) untuk:
1. Mengompilasi file `.cs3` untuk setiap modul ekstensi.
2. Menghasilkan `plugins.json`.
3. Mempublikasikan `.cs3`, `plugins.json`, dan `repo.json` ke branch `builds`.

Pastikan di pengaturan GitHub repository:
- **Settings → Actions → General → Workflow permissions**: pilih **Read and write permissions**.

## Build Lokal

```bash
chmod +x gradlew
./gradlew MovieBoxProvider:make
./gradlew make makePluginsJson
```

File hasil build akan berada di:
- `MovieBoxProvider/build/MovieBoxProvider.cs3`
- `build/plugins.json`

## Catatan

- Ekstensi ini hanya mengambil stream dan subtitle yang tersedia secara publik dari endpoint web `moviebox26.com` (tanpa melewati login berbayar, VIP lock, DRM, atau CAPTCHA).
- Item bertanda `vipLocked` akan dilewati secara otomatis.
- Sebagian CDN media dapat membatasi akses berdasarkan lokasi/IP (HTTP 429) tergantung jaringan pengguna.
- Struktur project mengikuti template resmi [`recloudstream/TestPlugins`](https://github.com/recloudstream/TestPlugins).
