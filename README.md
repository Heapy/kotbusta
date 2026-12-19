# Kotbusta - Digital Books Library

A modern web application for browsing, searching, and downloading books that using Flibusta (MyHomeLib) digital library format. Built with Kotlin/Ktor backend and Preact frontend.

![Coverage](.github/badges/coverage.svg)

## Features

- 📚 **Browse Books**: View books with covers, metadata, and descriptions
- 🔍 **Advanced Search**: Search by title, author, genre, language, and enriched annotations
- 🧠 **Semantic Search**: Optional local ONNX embeddings for KNN search and similar-book recommendations
- 📥 **Format Conversion**: Download books as the original FB2 or convert to EPUB (via Pandoc)
- 📤 **Send to Kindle**: Queue EPUB deliveries to registered Kindle devices
- 📎 **Upload to Kindle**: Send your own EPUB, PDF or FB2 file to a Kindle device without adding it to the library
- 🔐 **Google OAuth**: Secure authentication with Google accounts
- 📈 **Operations**: Health and Prometheus metrics endpoints
- 📱 **Responsive Design**: Works on desktop and mobile devices

## Technology Stack

**Backend:**
- Kotlin + Ktor
- SQLite database with jOOQ
- Embedded Lucene search index
- Optional DJL/ONNX semantic embedding worker
- Micrometer/Prometheus metrics
- Google OAuth authentication
- RESTful API design

**Frontend:**
- Preact (no bundler)
- Modern CSS with CSS Grid/Flexbox
- Native ES modules
- Progressive Web App features

**Infrastructure:**
- Docker & Docker Compose
- Pandoc-based conversion service
- Read-Only Volume mounts for book data

## Quick Start

### Prerequisites

- Docker and Docker Compose
- Your digital library in Flibusta format (FB2 files and INPX metadata)
- Google OAuth credentials

### Deployment

1. **Clone the repository**
   ```bash
   git clone https://github.com/Heapy/kotbusta.git
   cd kotbusta
   ```

2. **Set up environment variables**
   ```bash
   cp .env.example .env
   ```

   Edit `.env` and configure the following required variables:
   - `KOTBUSTA_GOOGLE_CLIENT_ID` - Your Google OAuth client ID
   - `KOTBUSTA_GOOGLE_CLIENT_SECRET` - Your Google OAuth client secret
   - `KOTBUSTA_GOOGLE_REDIRECT_URI` - OAuth redirect URI (e.g., `https://yourdomain.com/callback`)
   - `KOTBUSTA_SESSION_SIGN_KEY` - Session signing key. Auto-generated if not provided, but for production set it explicitly: with auto-generated keys every restart invalidates existing sessions (all users are logged out).
   - `KOTBUSTA_SESSION_ENCRYPT_KEY` - Session encryption key (same caveat as the sign key — set it explicitly for production)
   - `KOTBUSTA_ADMIN_EMAIL` - Your admin email address
   - `KOTBUSTA_DB_PATH` - Path to SQLite database file (required; e.g. `/data/db/kotbusta.db`)
   - `KOTBUSTA_LUCENE_INDEX_PATH` - Dedicated writable directory for Lucene (Compose default `/data/db/lucene`). Keep SQLite, book archives and uploads outside it. Each rebuild needs space for both the current and new index. Files from the old flat index layout are preserved.
   - `KOTBUSTA_BOOKS_DATA_PATH_LOCAL` - Local path to your Flibusta book archives

   Optional, for uploading your own files to Kindle:
   - `KOTBUSTA_KINDLE_UPLOAD_PATH` - Writable directory holding uploaded files until they are sent (defaults to a sibling of `KOTBUSTA_DB_PATH`)
   - `KOTBUSTA_KINDLE_UPLOAD_MAX_BYTES` - Largest accepted upload (default 25 MiB; SES cannot email more)

3. **Prepare your Flibusta data**
   ```bash
   # Create directory for book data if it doesn't exist
   mkdir -p /path/to/flibusta/books

   # Your directory should contain:
   # - fb2-*.zip archives with books
   # - flibusta_fb2_local.inpx metadata file
   ```

4. **Run the application**
   ```bash
   docker compose -f deploy/prod/docker-compose.yml up -d
   ```

5. **Monitor the startup**
   ```bash
   # Check logs to ensure services started correctly
   docker compose -f deploy/prod/docker-compose.yml logs -f

   # Verify containers are running
   docker compose -f deploy/prod/docker-compose.yml ps
   ```

6. **Initial setup**
   - Navigate to your configured URL (e.g., `https://yourdomain.com`)
   - Login with Google using your admin email
   - Go to the Admin panel
   - Run the import process to index your book collection
   - The INPX must contain a complete catalog. No INP files, zero importable books, an entirely malformed INP file or more malformed than readable records abort the import.
   - If the unique book count drops by more than `KOTBUSTA_IMPORT_MAX_DROP_PERCENT` (default 20, range 0–100), the admin panel shows both counts. **Replace catalog** applies the staged snapshot. **Discard import** keeps the old catalog. A restart cancels pending reviews.
   - A completed import starts a Lucene rebuild. Once the new index is ready, Kotbusta refreshes the LiveLib list on the home page.
   - Books with unchanged IDs and titles keep their previous ratings while the refresh runs or if LiveLib is unavailable.
   - Setting `KOTBUSTA_FEATURED_WORKER_INTERVAL_MS=0` in the service environment disables both scheduled and post-import LiveLib requests.

7. **Verify installation**
   - Check that books appear in the catalog
   - Test search functionality
   - Try downloading a book as FB2 and EPUB

### Development Setup

1. **Clone the repository and restore the build plugins**
   ```bash
   git clone git@github.com:Heapy/kotbusta.git
   cd kotbusta
   ./ktc-plugins sync
   ./ktc-plugins verify
   ```

2. **Set up environment**
   ```bash
   cp .env.example .env
   # Edit .env
   ```

3. **Configure Google OAuth**
   - Go to [Google Console](https://console.developers.google.com/)
   - Create a new project or select existing
   - Create OAuth 2.0 credentials
   - Add authorized redirect URI: `http://localhost:8080/callback`
   - Copy Client ID and Secret to `.env`
   - Add your email address as ad

4. **Prepare book data**
   ```bash
   # Create directory for your Flibusta data
   mkdir books-data
   # Copy your FB2 archives and INPX files here
   # Structure should match: books-data/fb2-*.zip, books-data/flibusta_fb2_local.inpx
   ```

5. **Start the application**
   ```bash
   ./kotlin run -m kotbusta
   ```

   The Kotlin Toolchain wrapper provisions the configured JDK 25 Liberica toolchain. The SQLite database will be created automatically on first run.

6. **Access the application**
   - Open http://localhost:8080
   - Click "Login with Google" to authenticate
   - Go to "Admin" and run import
   - Start browsing your digital library!

## API Endpoints

### Public Endpoints
- `GET /login` - Redirects to `/oauth/google`
- `GET /oauth/google` - Redirect to Google OAuth login page
- `GET /callback` - Google OAuth callback
- `GET /logout` - Logout clearing session data
- `GET /health` - `searchAvailable` reports whether queries can use an index. `search` reports the latest rebuild state (`BUILDING`, `READY`, `FAILED`). A failed rebuild can leave the previous index available. Check `searchLastSuccessfulBuild` and `searchLastError` for context.
- `GET /metrics` - Prometheus metrics, optionally protected by `KOTBUSTA_METRICS_TOKEN`.
  `kotbusta_kindle_send_total` carries a `queue` label (`catalog` for library books,
  `upload` for user files), so queries that expect one series per `outcome` must
  aggregate over it.

### Authenticated Endpoints
- `GET /api/me` - Get current user information
- `GET /api/books` - List books with pagination
- `GET /api/search/books` - Search books
- `GET /api/books/{id}` - Get book details
- `GET /api/books/{id}/cover` - Get book cover image
- `GET /api/books/{id}/similar` - Get similar books
- `GET /api/books/{id}/download/{format}` - Download book as `fb2` or `epub`
- `GET /api/kindle/devices` - List Kindle devices
- `POST /api/kindle/devices` - Add a Kindle device
- `PUT /api/kindle/devices/{id}` - Update a Kindle device
- `DELETE /api/kindle/devices/{id}` - Delete a Kindle device
- `POST /api/books/{id}/send-to-kindle` - Queue an EPUB delivery
- `POST /api/kindle/uploads?deviceId={id}` - Upload your own EPUB, PDF or FB2 file (multipart part `file`) and queue it
- `GET /api/kindle/sends` - List Kindle send history. Catalog sends and uploads share
  the list but keep separate id sequences, so an item is identified by `source` plus `id`

### Admin Endpoints
- `GET /api/admin/status` - Check admin rights status
- `POST /api/admin/import` - Start book import process
- `POST /api/admin/import/{id}/confirm` or `/discard` - Resolve the pending import using the `review.id` from `GET /api/admin/jobs`. A stale decision returns 409.
- `GET /api/admin/jobs` - Get all import jobs and their status

## Development

### Running Locally

1. **Backend development**
   ```bash
   ./kotlin run -m kotbusta
   ```

   Navigate to http://localhost:8080.

2. **Frontend development**
   - Edit files in `src/main/resources/static/`
   - No build process needed, Kotbusta uses native ES modules
   - Reload browser to see changes

### Build and Verification

The project uses Kotlin Toolchain 0.15.0. After cloning or pulling changes to
`ktc-plugins.lock.yaml`, run `./ktc-plugins sync` and `./ktc-plugins verify`.
These commands restore and verify Heapy's [Application](https://github.com/Heapy/ktc-application)
and [Kover](https://github.com/Heapy/ktc-kover) plugins. Install Pandoc to include EPUB conversion tests.

```bash
# Unpack the test data once per checkout
src/test/resources/unpack-flibusta-sample.sh

# Run the same JVM build and tests as CI
./kotlin build --platform jvm
./kotlin test --platform jvm

# Run application tests with Kover and refresh the coverage badge
./generate-coverage-badge.sh

# Create the installed application and reproducible TAR
./kotlin do installDist -m kotbusta
./kotlin do distTar -m kotbusta
```

The distribution archive is `build/tasks/_kotbusta_distTar@application/kotbusta.tar`.
The HTML coverage report is `build/tasks/_kotbusta_koverReport@kover/html/index.html`.
Use `./generate-coverage-badge.sh --from-report` to reuse the existing XML report.

GitHub Actions runs the JVM checks on GitHub-hosted Ubuntu runners using
`Heapy/setup-ktc-plugins`, `Heapy/setup-ktc`, and `Heapy/ktc-check`.
Pushes to `main` publish the tested distribution to GHCR for AMD64 and ARM64.
The base image has a separate manual workflow.

### Generate jOOQ Sources

Set `KOTBUSTA_DB_PATH` in `.env`, then run the dedicated code-generation module from the project root:

```bash
./kotlin run -m dataops-codegen --working-dir=.
```

### Database Schema

Kotbusta checks the SQLite layout on startup and before replacing the catalog.
Older databases can report migrations 1–3 while still cascading book deletions to
user data. If startup reports an incompatible schema, back up the database and
migrate it separately before importing. Keep the migration history intact.

The application uses SQLite with the following main tables:
- `books` - Book metadata and file paths
- `authors` - Author information
- `series` - Book series
- `genres` - Genre information
- `book_authors` - Book/author links
- `book_genres` - Book/genre links
- `book_enrichment` - Extracted annotations, embeddings, and enrichment status
- `users` - User accounts (from Google OAuth)
- `kindle_devices` - User Kindle addresses
- `kindle_send_queue` - Pending and historical Kindle deliveries
- `kindle_send_events` - Delivery event history
- `kindle_upload_queue` - Uploaded files queued for Kindle delivery

### File Structure

```
kotbusta/
├── kotlin                       # Kotlin Toolchain wrapper
├── ktc-plugins                  # Heapy plugin installer
├── ktc-plugins.yaml             # Plugin versions
├── ktc-plugins.lock.yaml        # Plugin commits and checksums
├── project.yaml                 # Project modules and plugins
├── module.yaml                  # Application module
├── libs.versions.toml           # Shared dependency catalog
├── plugins/                     # Downloaded build plugins (ignored by Git)
├── dataops/                     # Database migrations and data-access module
├── tools/dataops-codegen/       # jOOQ code-generation application
├── src/main/kotlin/io/heapy/kotbusta/
│   ├── Application.kt         # Main application entry point
│   ├── ApplicationModule.kt   # Dependency injection and bean configuration
│   ├── coroutines/            # Coroutine utilities and context
│   ├── dao/                   # Data access objects (deprecated, being migrated to repository)
│   ├── database/              # Database setup and transaction management
│   ├── jooq/                  # jOOQ generated code (tables, records, enums)
│   ├── ktor/                  # Ktor routes and HTTP modules
│   ├── mapper/                # Data mapping utilities
│   ├── model/                 # Domain models and DTOs
│   ├── parser/                # FB2/INPX file parsers
│   ├── repository/            # Repository layer for data access
│   └── service/               # Business logic and services
├── src/main/resources/
│   ├── static/                # Frontend files (HTML, CSS, JS)
│   └── logback.xml            # Logging configuration
└── .env                         # Application configuration
```

## Documentation

- [INP File Format](docs/INP.md) - Detailed documentation about the INP/INPX file format used by Flibusta for metadata cataloging

## Configuration

### Environment Variables

Edit the `.env` file to configure all aspects of the application.

### Ktor Configuration

Edit `src/main/resources/application.conf` to add additional ktor modules and adjust ktor configuration.

### Logs

```bash
# Follow logs in real-time
docker-compose logs -f
```

## Contributing

1. Fork the repository
2. Create a feature branch
3. Make your changes
4. Add tests if applicable
5. Submit a pull request

## License

This project is licensed under the AGPL-3.0 - see the [LICENSE](LICENSE) file for details.

## Acknowledgments

- Flibusta for the original digital library format
- Pandoc for format conversion
- Preact team for the lightweight framework
- Ktor team for the excellent Kotlin framework
