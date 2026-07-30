# wg-tun release webservice

Serves the signed APKs: an index page, a stable `/current` link, and `/upload` for the build
machine. Deployment follows the conventions of `tk-calendar-webservice` — Flask behind gunicorn on
Cloud Run, `europe-west3` — but in a **project of its own**, so billing, permissions and outages
are separate from anything else.

| | |
|---|---|
| Project | `wg-tun-releases` (globally unique; change it in `gcloud_setup.bat` if taken) |
| Region | `europe-west3` |
| Registry | `wgtun-repo` |
| Service | `wgtun-releases` |
| Bucket | `wg-tun-releases-apk` |
| Runtime identity | `wgtun-run@wg-tun-releases.iam.gserviceaccount.com` |

The service runs under its own service account with exactly two permissions — objects in the
bucket, and reading the upload token. Not the project default, which may do considerably more.

## Endpoints

| Route | Auth | What |
|---|---|---|
| `GET /` | — | HTML index, newest first |
| `GET /current` | — | 302 to the newest APK. This is what Obtainium points at |
| `GET /current.json` | — | version, versionCode, commit, sha256, url |
| `GET /download/<file>` | — | the APK, `application/vnd.android.package-archive` |
| `POST /upload` | Bearer | one signed APK plus `versionCode` |
| `GET /health` | — | liveness, and whether uploads are configured |

## Why downloads are open and uploads are not

The APK contains no secrets. WireGuard keys live in the app's Room database on the device, never in
the package — so a public download is "anyone may have my app", not a key leak. And Android checks
the signing certificate on update: a package signed with a different key **cannot** install over
the installed one, so a substituted file fails to install rather than quietly replacing anything.

The upload side is the opposite. An open upload endpoint that serves APKs is a way to get a hostile
package onto the phone that trusts this URL, so it needs the bearer token — kept in Secret Manager,
never in the image, never in a build log.

Two things this deliberately does not do: it does not check the uploaded APK's signature (the
build machine is the only holder of the key, so there is nothing to compare against server-side),
and it does not rate-limit. Neither matters while the token is the only way in and the token is
random; both would if the service ever accepted uploads from more than one place.

## First-time setup

```batch
gcloud_setup.bat
```

Eight steps, each skipped if already done, so it is safe to re-run: creates the GCP project, links
the billing account (picked automatically when there is exactly one open), enables the APIs,
creates the Artifact Registry repo and the bucket, creates the runtime service account, generates
a random upload token into Secret Manager, and grants the four permissions involved.

Two things that will stop it. **The project ID is globally unique** — if `wg-tun-releases` is taken
by anyone, step 1 fails and you change `PROJECT_ID` at the top. So is the **bucket name**, in a
separate namespace, which is why it defaults to `<project>-apk`; if you change either, change
`_BUCKET` in `cloudbuild.yaml` to match.

**It prints the upload token once** — put it in `wgtun-upload.properties` in the project root
(gitignored):

```properties
uploadUrl=https://wgtun-releases-....a.run.app
uploadToken=...
```

## Deploy

```batch
gcloud_build.bat
```

Builds, pushes and deploys via `cloudbuild.yaml`, then prints the service URL.

## Publishing a build

From the project root, after committing:

```
gradlew :app:uploadRelease
```

That runs `publishRelease` first (which refuses a dirty working tree, so the commit hash in the
file name means something), then POSTs the APK. `dist/` stays as it is — Syncthing still mirrors it
to the phone, so there are two independent routes and neither is load-bearing on its own.

## Local run

```batch
set WGTUN_UPLOAD_TOKEN=dev
set WGTUN_BUCKET=wgtun-releases
python app.py
```

Needs application-default credentials for the bucket: `gcloud auth application-default login`.

## Obtainium

Add an app with the service URL, source type **HTML**. It follows the links on the index page and
takes the newest; `/current.json` carries the same information if you would rather poll it.

## Cost

Cloud Run scales to zero, so idle costs nothing. Storage is a few cents a month for a handful of
20 MiB files; egress is a few cents per gigabyte pulled. Well inside the free tier at this volume.

Because it is its own project, the bill is itemised separately — and `gcloud projects delete
wg-tun-releases` removes the whole thing, which is the other reason not to have put it next to
something you want to keep.
