# Deploying VideoOps to production

One EC2 server in Mumbai runs everything behind **https://videoops.rajeshwar.in**:

```text
browser ──https──▶ Caddy (certificate, Angular files) ──/api──▶ API ──▶ SQS ──▶ worker (FFmpeg)
   │                                                              │                  │
   └────────── uploads and downloads go straight to S3 ◀──────────┴── Neon (Postgres) ┘
```

- **Caddy** gets and renews the https certificate itself, serves the Angular app and passes `/api/*` to the API.
- **API** runs with the `prod` profile. It refuses to start if a protection is off or a secret is missing.
- **Worker** runs with the `worker` profile and converts one video at a time.
- **AWS access** comes from the server's IAM role. No AWS keys on the server, no bridge script.
- **Database** is a separate Neon project, so production never touches development data.

Work through the sections in order. Placeholders look like `<THIS>`.

| You will create | Name used below |
|---|---|
| S3 bucket (Mumbai) | `<BUCKET>`, e.g. `videoops-prod-rs11` |
| SQS queue + dead-letter queue (Mumbai) | `videoops-prod-render`, `videoops-prod-render-dlq` |
| IAM policy and role | `videoops-prod-access`, `videoops-prod-ec2` |
| EC2 instance + Elastic IP | `videoops-prod`, `<SERVER_IP>` |
| Neon project (Singapore) | `videoops-prod` |
| Google OAuth web client | "VideoOps production" |
| DNS record at Hostinger | `videoops` → `<SERVER_IP>` |

---

## 1. AWS: storage, queue and access (region Asia Pacific (Mumbai) ap-south-1)

Check the region selector at the top right of the AWS console says **Mumbai** for every step.

### 1.1 S3 bucket

S3 → **Create bucket**

- Bucket name: `<BUCKET>` (must be unique across all of AWS).
- Object Ownership: **ACLs disabled**.
- **Block all public access: on.** The app only uses short-lived signed links.
- Bucket Versioning: **Disable.** Clean-up refuses to delete files from a versioned bucket. If it ever says "Suspended", that is not the same as disabled.
- Default encryption: SSE-S3 (the default).

Then open the bucket → **Permissions** → **Cross-origin resource sharing (CORS)** → Edit, and paste:

```json
[
  {
    "AllowedOrigins": ["https://videoops.rajeshwar.in"],
    "AllowedMethods": ["PUT", "GET", "HEAD"],
    "AllowedHeaders": ["*"],
    "ExposeHeaders": ["ETag"],
    "MaxAgeSeconds": 3000
  }
]
```

Browsers upload straight to S3, so without this rule uploads fail with a CORS error. Your dev bucket has the same rule for `http://localhost:4200`.

### 1.2 SQS queues

SQS → **Create queue**, first the dead-letter queue:

- Type **Standard**, name `videoops-prod-render-dlq`, message retention **14 days**.

Then the main queue:

- Type **Standard**, name `videoops-prod-render`.
- Visibility timeout **30 seconds** (the worker extends it while it converts).
- Message retention **4 days**, receive message wait time **20 seconds**.
- Dead-letter queue: **Enabled**, choose `videoops-prod-render-dlq`, maximum receives **10**.

If your dev queue uses other values that you know work, use those. Copy the main queue's **URL** (`https://sqs.ap-south-1.amazonaws.com/<ACCOUNT_ID>/videoops-prod-render`).

### 1.3 IAM policy and role

IAM → Policies → **Create policy** → JSON, replace `<BUCKET>` and `<ACCOUNT_ID>`:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "VideoFiles",
      "Effect": "Allow",
      "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"],
      "Resource": "arn:aws:s3:::<BUCKET>/*"
    },
    {
      "Sid": "BucketVersioningCheck",
      "Effect": "Allow",
      "Action": ["s3:GetBucketVersioning"],
      "Resource": "arn:aws:s3:::<BUCKET>"
    },
    {
      "Sid": "RenderQueue",
      "Effect": "Allow",
      "Action": ["sqs:SendMessage", "sqs:ReceiveMessage", "sqs:DeleteMessage",
                 "sqs:ChangeMessageVisibility", "sqs:GetQueueAttributes"],
      "Resource": "arn:aws:sqs:ap-south-1:<ACCOUNT_ID>:videoops-prod-render"
    }
  ]
}
```

Name it `videoops-prod-access`. These are exactly the calls the code makes and nothing more.

IAM → Roles → **Create role** → Trusted entity **AWS service**, use case **EC2** → attach `videoops-prod-access` → name `videoops-prod-ec2`.

### 1.4 EC2 server

EC2 → **Launch instance**

- Name `videoops-prod`.
- Image: **Ubuntu Server 24.04 LTS**, 64-bit (x86).
- Instance type: **t3a.medium** (2 vCPU, 4 GiB).
- Key pair: **Create new key pair**, type ED25519, format `.pem`. Keep the file safe; it is the only way to log in.
- Network settings → Create security group `videoops-web`:
  - SSH (22) from **My IP** only
  - HTTP (80) from anywhere
  - HTTPS (443) from anywhere
  - optional: Custom UDP 443 from anywhere (HTTP/3)
  - **Never** open 8080.
- Storage: **30 GiB gp3**.
- Advanced details:
  - IAM instance profile: **videoops-prod-ec2**
  - Metadata accessible: Enabled. Metadata version: **V2 only (token required)**.
  - Metadata response hop limit: **2**. Containers need one extra hop to reach the role's credentials. With 1, the worker logs "Unable to load credentials".
  - Credit specification: **Unlimited**. FFmpeg needs full CPU for a short while; with "Standard", a server out of CPU credits slows down until conversions hit their time limit. Section 9 adds a cost alarm.

After launch: EC2 → **Elastic IPs** → Allocate → **Associate** with `videoops-prod`. This fixed address is `<SERVER_IP>`; the DNS record points to it. AWS charges a small hourly fee for each public IPv4 address.

---

## 2. Neon: the production database

Neon console → **New project**

- Name `videoops-prod`, Postgres version: the same as your dev project.
- Region: **AWS Asia Pacific (Singapore)**. Neon has no Mumbai region; Singapore is the closest.
- Compute: autoscaling **0.25 to 0.25 CU**, scale to zero **on**.

Open **Connect** and copy two connection strings:

- **Connection pooling on** (host contains `-pooler`) → `DB_URL`
- **Connection pooling off** → `DB_DIRECT_URL` (Flyway runs migrations through it)

Neon shows `postgresql://<user>:<password>@<host>/<database>?sslmode=require&channel_binding=require`. Turn it into:

```text
DB_URL=jdbc:postgresql://<pooled-host>/<database>?sslmode=require
DB_USERNAME=<user>
DB_PASSWORD=<password>
```

Leave out `channel_binding=require`. The tables are created automatically (migrations V1–V18) the first time the API starts.

---

## 3. Google sign-in: a production OAuth client

[Google Cloud console](https://console.cloud.google.com) → APIs & Services → **Credentials** → Create credentials → **OAuth client ID**

- Application type **Web application**, name "VideoOps production".
- Authorized JavaScript origins: **`https://videoops.rajeshwar.in`** (exactly, no slash at the end).
- Authorized redirect URIs: none (the Google button works without one).

Copy the **Client ID** (`...apps.googleusercontent.com`) → `GOOGLE_CLIENT_ID`.

On the OAuth consent screen (Google Auth Platform → **Audience**): while the publishing status is **Testing**, only listed test users can sign in. Click **Publish app** for the beta. VideoOps asks only for basic sign-in (name, email), which needs no Google review. Under **Branding**, add the app name, your support email and `https://videoops.rajeshwar.in` as the home page.

---

## 4. DNS at Hostinger

hPanel → **Domains** → `rajeshwar.in` → **DNS / Nameservers** → DNS records → add:

| Type | Name | Points to | TTL |
|---|---|---|---|
| A | `videoops` | `<SERVER_IP>` | 300 |

Your main site on `rajeshwar.in` is not affected. If the page says the domain uses other nameservers (for example Cloudflare), add the record there instead.

Check from PowerShell (it can take a few minutes, rarely a few hours):

```powershell
Resolve-DnsName videoops.rajeshwar.in -Type A
```

It must show `<SERVER_IP>` before Caddy can get the certificate. If `rajeshwar.in` has CAA records, one must allow `letsencrypt.org`.

---

## 5. The image: make it public on GitHub

CI publishes a tested image for every merge to `main` as `ghcr.io/rsr11/videoops-backend:sha-<commit>`.

1. GitHub → your profile → **Packages** → `videoops-backend` → **Package settings** → Change visibility → **Public**. The code is public anyway; this lets the server pull without a token.
2. Find the tag: repo → **Actions** → the latest run on `main` → job "Verify and publish to GHCR" → summary **Commit tag**, e.g. `ghcr.io/rsr11/videoops-backend:sha-a8bde38...`. That is `<IMAGE>`.

---

## 6. Set up the server

From PowerShell on your PC (the first time, Windows may say the key file is "too open"; then run the `icacls` line):

```powershell
icacls C:\keys\videoops-prod.pem /inheritance:r /grant:r "$($env:USERNAME):R"
ssh -i C:\keys\videoops-prod.pem ubuntu@<SERVER_IP>
```

On the server:

```bash
sudo apt-get update && sudo apt-get -y upgrade

# 2 GB swap as a safety net for the 4 GB server
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# Docker Engine and the Compose plugin
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker ubuntu
exit
```

Log in again (so the docker group applies), then:

```bash
# The IAM role must answer; this prints videoops-prod-ec2
TOKEN=$(curl -s -X PUT http://169.254.169.254/latest/api/token -H "X-aws-ec2-metadata-token-ttl-seconds: 60")
curl -s -H "X-aws-ec2-metadata-token: $TOKEN" http://169.254.169.254/latest/meta-data/iam/security-credentials/; echo

sudo mkdir -p /opt/videoops && sudo chown ubuntu:ubuntu /opt/videoops
git clone https://github.com/rsr11/Videoops-backend.git /opt/videoops/backend
cd /opt/videoops/backend/deploy
```

---

## 7. Configuration and secrets (on the server only)

Still in `/opt/videoops/backend/deploy`:

```bash
cp api.env.example api.env
cp worker.env.example worker.env
chmod 600 api.env worker.env
openssl rand -base64 32        # the NEW JWT secret: paste it into api.env
nano api.env                   # fill in every value
nano worker.env                # same database, bucket and queue values
echo 'VIDEOOPS_IMAGE=<IMAGE>' > .env
mkdir -p site
```

`api.env`, `worker.env`, `.env` and `site/` are ignored by Git, so `git pull` never touches them. Never paste their contents into chats or issues.

---

## 8. First start

```bash
cd /opt/videoops/backend/deploy
docker compose -f compose.prod.yaml run --rm --no-deps caddy caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
docker compose -f compose.prod.yaml pull
docker compose -f compose.prod.yaml up -d
docker compose -f compose.prod.yaml ps
```

Within about two minutes all three services should be **running**, the API **healthy**. Check the logs:

```bash
docker compose -f compose.prod.yaml logs api    | grep -E "now at version|Production configuration refused|Started VideoopsApiApplication"
docker compose -f compose.prod.yaml logs worker | grep -E "polling enabled|readiness check passed|Unable to load credentials"
docker compose -f compose.prod.yaml logs caddy  | grep -iE "certificate obtained|error"
```

Expected:

- API: `now at version v18`, then `Started VideoopsApiApplication`.
- Worker: `VideoOps worker polling enabled` and `Worker SQS queue readiness check passed`.
- Caddy: `certificate obtained successfully` for videoops.rajeshwar.in.

If the API prints `Production configuration refused: ...`, the message lists every missing or wrong value. Fix `api.env` and run `docker compose -f compose.prod.yaml up -d` again.

### Upload the frontend

On your PC:

```powershell
Set-Location D:\Projects\videoops-web
git switch main
git pull
npm ci
npx ng build
scp -i C:\keys\videoops-prod.pem -r dist\videoops-web\browser ubuntu@<SERVER_IP>:/opt/videoops/site-new
```

On the server (copies into the folder Caddy already serves, no restart needed):

```bash
rsync -a --delete /opt/videoops/site-new/ /opt/videoops/backend/deploy/site/ && rm -rf /opt/videoops/site-new
```

---

## 9. Check everything end to end

In a browser, open **https://videoops.rajeshwar.in**:

1. The padlock shows a valid certificate and the landing page loads.
2. **Sign in with Google** works.
3. DevTools → Application → Cookies: `videoops_refresh` is **Secure**, **HttpOnly**, SameSite **Strict**.
4. Upload a short MP4, convert it to vertical, download the result.
5. Reload the page: you stay signed in. Account shows plan **Free**.
6. `https://videoops.rajeshwar.in/actuator/health` shows **404** (health stays internal).

On the server:

```bash
docker compose -f compose.prod.yaml logs --since 10m api worker | grep -iE "error|exception" | tail -20
```

In AWS, the bucket now has `uploads/` and `outputs/` files; in Neon, `videoops_users` has your row.

### Cost alarms (do this the same day)

- **AWS Budgets** → Create budget → Monthly cost budget, e.g. **$25**, email alert at 80%.
- **CloudWatch** → Alarms → EC2 metric **CPUSurplusCreditsCharged** for `videoops-prod`, alarm when > 0. It means the Unlimited credits are costing extra.
- Neon's **Usage** page shows compute hours; with no visitors the database should sleep most of the day.

---

## 10. After a day: turn off the dry runs

Clean-up and automatic deletion start in dry-run mode and only log what they would delete:

```bash
docker compose -f compose.prod.yaml logs api | grep -E "Retention dry run|Cleanup dry run"
```

If the numbers make sense, set both to `false` in `api.env`, then recreate the API:

```bash
nano api.env    # VIDEOOPS_CLEANUP_DRY_RUN=false and VIDEOOPS_RETENTION_DRY_RUN=false
docker compose -f compose.prod.yaml up -d api
```

---

## 11. Day-to-day operations

**Deploy a new backend version** (after a PR is merged and CI is green):

```bash
cd /opt/videoops/backend && git pull            # picks up changes to compose.prod.yaml or the Caddyfile
cd deploy
echo 'VIDEOOPS_IMAGE=<NEW_IMAGE>' > .env
docker compose -f compose.prod.yaml pull
docker compose -f compose.prod.yaml up -d
```

New migrations run automatically when the API starts. The worker finishes a running conversion before it stops (up to 10 minutes).

**Deploy a new frontend version:** repeat "Upload the frontend" in section 8.

**Pause new uploads and jobs** (Neon SQL editor, no restart):

```sql
UPDATE videoops_site_settings SET paused = TRUE,  updated_at = now();   -- pause
UPDATE videoops_site_settings SET paused = FALSE, updated_at = now();   -- resume
```

**Roll back:** put the previous `<IMAGE>` in `.env` and run `up -d`. This is only safe if the newer version added no database migration.

**Stop everything:** `docker compose -f compose.prod.yaml down`. Data stays in Neon and S3; certificates stay in the `caddy_data` volume.

**Logs:** `docker compose -f compose.prod.yaml logs --since 1h -f api worker`.

---

## 12. Troubleshooting

| What you see | Likely cause |
|---|---|
| Caddy: no certificate, browser warning | DNS not pointing to `<SERVER_IP>` yet, port 80 or 443 closed, or a CAA record that excludes Let's Encrypt |
| Google: "origin is not allowed" | `https://videoops.rajeshwar.in` missing from the OAuth client's JavaScript origins (changes can take a few minutes) |
| Sign-in refused with 403 | `VIDEOOPS_PUBLIC_ORIGIN` is not exactly `https://videoops.rajeshwar.in` |
| Upload fails, browser console says CORS | Bucket CORS rule missing or with a different origin |
| Jobs stay "Pending" | Worker logs: `AccessDenied` (IAM policy or ARNs), `Unable to load credentials` (hop limit not 2), wrong queue URL |
| Jobs fail with "timed out" | Server out of CPU credits (Standard credits), or the video is too heavy |
| `Production configuration refused` | The message lists what to fix in `api.env` |
| Containers restart, `docker stats` near the limits | Memory; check the worker while a conversion runs |
