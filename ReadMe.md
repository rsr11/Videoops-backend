# VideoOps API

[![CI](https://github.com/rsr11/Videoops-backend/actions/workflows/videoops-ci.yml/badge.svg?branch=main)](https://github.com/rsr11/Videoops-backend/actions/workflows/videoops-ci.yml)

**One video. Every format.** VideoOps turns an MP4 into vertical 9:16, square 1:1 or landscape 16:9.

This repository is the Java and Spring Boot API and the FFmpeg worker. The Angular app is in [Videoops-frontend](https://github.com/rsr11/Videoops-frontend).

> **Status:** in active development. It runs locally from end to end and is not deployed yet.
>
> **License:** you're welcome to read and review this code, but it is not open source. See [License](#license).

## What it does

- **Google sign-in** with sessions that last across visits, and sign-out on one device or all of them.
- **Direct uploads:** the browser uploads to S3 with a short-lived signed link. Video files never pass through the API.
- **Background conversion:** jobs go through a queue to an FFmpeg worker, so a slow conversion never blocks the API.
- **Plans and limits:** daily, monthly and parallel job limits, video length and file size, all per plan.
- **Clear failures:** a failed job says why, with a stable code such as `VIDEO_TOO_LONG` or `UNREADABLE_VIDEO`.
- **Automatic clean-up:** finished jobs are deleted after the plan's retention period, and abandoned uploads are removed.

## How it works

```mermaid
flowchart LR
  web["Angular app"]
  api["Spring Boot API"]
  s3[("Amazon S3")]
  db[("PostgreSQL")]
  sqs[["Amazon SQS"]]
  worker["FFmpeg worker"]

  web -->|"sign in, request upload, start job"| api
  web -->|"upload and download directly"| s3
  api -->|"job and outbox event"| db
  api -->|"dispatch"| sqs
  sqs --> worker
  worker -->|"read original, save result"| s3
  worker -->|"update job"| db
```

1. The app asks for an upload. The API reserves the user's quota and returns a signed S3 link that expires after five minutes.
2. The browser uploads the file straight to S3.
3. The app starts a job. The API checks the uploaded file, then saves the job and an outbox event in one transaction.
4. A dispatcher publishes the outbox event to SQS, so a job is never lost between the database and the queue.
5. The worker claims the job with a lease, checks the video's length with ffprobe, converts it with FFmpeg and uploads the result.
6. The app polls the job and downloads the result through another short-lived signed link.

The API and the worker are the same Spring Boot application, started with different profiles.

## Engineering highlights

- **Careful sessions.** Google sign-in uses a single-use nonce tied to an HttpOnly cookie. Access tokens last 15 minutes. Refresh tokens rotate on every use, and reusing an old one revokes the whole session.
- **Locked down by default.** Every route is denied unless it is explicitly allowed. Session requests must come from the site's own origin, and cookies are HttpOnly and SameSite=Strict, plus Secure in production.
- **Each user sees only their own data.** Every query is scoped to the signed-in owner, and tests check that one user can't read, download or delete another's jobs.
- **Limits that hold under load.** Quotas, a site-wide daily limit and a sign-up cap are enforced with row locks and conditional updates, and tested with simultaneous requests. A pause switch in the database stops new work without a restart.
- **Reliable processing.** A transactional outbox, worker leases with heartbeats, retries with backoff, and permanent failures that stop retrying straight away.
- **Production on purpose.** A `prod` profile turns on every protection, and a startup guard refuses to run if one is missing or a development-only switch is on.
- **Safe schema changes.** 18 Flyway migrations, never edited after they are applied.
- **Tested on every pull request.** More than 340 tests, most against a real PostgreSQL in Testcontainers, run in GitHub Actions.

## API

| Method   | Route                                      | Purpose                                     |
| -------- | ------------------------------------------ | ------------------------------------------- |
| `POST`   | `/api/v1/auth/google/challenge`            | Start Google sign-in                        |
| `POST`   | `/api/v1/auth/google`                      | Finish Google sign-in                       |
| `POST`   | `/api/v1/auth/refresh`                     | New access token from the session cookie    |
| `POST`   | `/api/v1/auth/logout`                      | Sign out on this device                     |
| `POST`   | `/api/v1/auth/logout-all`                  | Sign out on every device                    |
| `GET`    | `/api/v1/auth/me`                          | The signed-in user                          |
| `POST`   | `/api/v1/workspace/uploads`                | Reserve an upload and get a signed S3 link  |
| `POST`   | `/api/v1/workspace/jobs`                   | Start a conversion                          |
| `GET`    | `/api/v1/workspace/jobs`                   | Job history, with filters and pages         |
| `GET`    | `/api/v1/workspace/jobs/{jobId}`           | One job                                     |
| `GET`    | `/api/v1/workspace/jobs/{jobId}/download-url` | Signed link to the result                |
| `DELETE` | `/api/v1/workspace/jobs/{jobId}`           | Delete a job and its files                  |
| `GET`    | `/api/v1/workspace/usage`                  | Usage, plan limits and whether the site is paused |
| `GET`    | `/actuator/health`                         | Health check                                |

Errors that the app should explain come back as `{"code": "...", "message": "..."}`, for example `DAILY_JOBS`, `SITE_BUSY` or `PAUSED`.

## Tech stack

| Area       | Tools                                                                 |
| ---------- | --------------------------------------------------------------------- |
| Backend    | Java 21, Spring Boot 4.2, Spring Security, JdbcTemplate and JPA       |
| Data       | PostgreSQL, Flyway                                                    |
| Video      | FFmpeg, ffprobe                                                       |
| Cloud      | Amazon S3, Amazon SQS, AWS SDK for Java 2                             |
| Frontend   | Angular 22 ([separate repo](https://github.com/rsr11/Videoops-frontend)) |
| Testing    | JUnit 5, Testcontainers, MockMvc                                      |
| Delivery   | Docker, Docker Compose, GitHub Actions                                |

## Run it locally

The tests need only Java 21 and Docker:

```sh
./mvnw test
```

Running the full app also needs your own PostgreSQL database, S3 bucket, SQS queue and Google OAuth web client:

1. Copy `.env.example` to `.env` and `compose.videoops.env.example` to `compose.videoops.env`, then fill in your values. Neither copy is committed.
2. On Windows, start the API and the worker in Docker with `.\scripts\start-videoops.ps1`. It checks your configuration first and never prints secrets.
3. The API listens on `http://127.0.0.1:8080`. Start the [frontend](https://github.com/rsr11/Videoops-frontend) to use it.

After changing the code, rebuild the image with `docker compose --env-file compose.videoops.env -f compose.videoops.yaml build api`.

## Project structure

```text
src/main/java/videoops_api/
  auth/        Google sign-in, tokens and sessions
  workspace/   Uploads, jobs, downloads and deletion for the signed-in user
  plan/        Plans and their limits
  quota/       Quotas, site-wide limits and rate limiting
  job/         Jobs and the outbox dispatcher
  worker/      Queue polling, leases, FFmpeg conversion and retries
  video/       Presets, ffprobe checks and FFmpeg errors
  cleanup/     Retention and removal of abandoned uploads
  config/      Security, profiles and AWS clients
src/main/resources/db/migration/   Flyway migrations
scripts/       Local Docker start-up for Windows
```

## Security

There are no keys or passwords in this repository. If you find a security problem, please email [rajeshwar.singh45411@gmail.com](mailto:rajeshwar.singh45411@gmail.com) instead of opening a public issue.

## License

Copyright © 2026 Rajeshwar Singh. All rights reserved.

You may read this code and run it on your own computer to evaluate my work. You may not reuse it, host it, sell it or present it as your own without written permission. The full terms are in [LICENSE](LICENSE).

## Author

**Rajeshwar Singh**, software engineer in India.

[GitHub](https://github.com/rsr11) · [Email](mailto:rajeshwar.singh45411@gmail.com)