# technologist-service

AI technologist jobs and document validation for Fixaverse. Job state is persisted in PostgreSQL; Flyway applies the schema migration at startup.

## Local development

Defaults are database, user, and password `technologist`. Set `DATABASE_URL` to override the default JDBC URL.

```bash
docker compose -f deploy/docker-compose.yml up -d technologist-postgres
./gradlew test
./gradlew run
```

The service listens on port `8095` (`PORT`). The API and DTOs are unchanged.

## Deploy

Pushes to `main` or `master` run tests and deploy the Compose stack to the configured VPS through GitHub Actions. The stack includes `technologist-postgres` with the persistent `technologist_pg` volume.
Part of Equipment + Technologist (draft-only) epic. See `masterdoc/docs/superpowers/specs/2026-07-22-equipment-technologist-design.md`.

```bash
./gradlew test
./gradlew run
```

## Deploy (VPS)

```bash
cd deploy && docker compose up -d --build --wait
```

Default port is `8095` via `PORT` (see `Application.kt`). Gateway reaches the service at `http://host.docker.internal:<port>`.
