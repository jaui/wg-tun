#!/usr/bin/env python3
"""
wg-tun release distribution.

Takes signed APKs from the build machine and serves them: an index page, a stable
``/current`` link for Obtainium, and ``/current.json`` for anything that wants to poll.

Deployment conventions follow tk-calendar-webservice: Flask behind gunicorn on Cloud Run,
``$PORT`` from the runtime, non-root user, europe-west3.

Run locally:
    set WGTUN_UPLOAD_TOKEN=dev
    set WGTUN_BUCKET=wgtun-releases
    python app.py
"""

import hashlib
import os
import re
import secrets
from datetime import datetime, timezone

from flask import Flask, Response, abort, jsonify, redirect, request
from google.cloud import storage

app = Flask(__name__)

# Google Cloud Run sets K_SERVICE automatically; same trick the calendar service uses.
IS_PRODUCTION = os.environ.get("K_SERVICE") is not None

BUCKET_NAME = os.environ.get("WGTUN_BUCKET", "wg-tun-releases-apk")

# Stripped, because a secret written with `echo x | gcloud secrets create` carries a trailing
# CRLF and one written from a file does not. A token that differs from the client's by invisible
# whitespace fails to compare, and the error it produces -- 401 -- says nothing about why.
UPLOAD_TOKEN = os.environ.get("WGTUN_UPLOAD_TOKEN", "").strip()

APK_CONTENT_TYPE = "application/vnd.android.package-archive"

# The build machine's naming convention, enforced here rather than trusted.
#
# A filename arriving over the network is an attacker-controlled string that this service turns
# into an object path. Matching it against exactly what `:app:publishRelease` produces means
# there is no traversal, no overwrite of an unrelated object, and no surprise content type.
APK_NAME = re.compile(r"^wg-tun-(\d+\.\d+\.\d+)-([0-9a-f]{7,40})-arm64\.apk$")

# ZIP local file header. An APK is a ZIP; anything else is not one, whatever it is called.
ZIP_MAGIC = b"PK\x03\x04"

MAX_UPLOAD_BYTES = 200 * 1024 * 1024

_client = None


def bucket():
    """The GCS bucket, created lazily so the app can start without credentials in tests."""
    global _client
    if _client is None:
        _client = storage.Client()
    return _client.bucket(BUCKET_NAME)


def require_token():
    """Rejects anything without the shared upload secret.

    Constant-time comparison because the alternative leaks the token one byte at a time to
    anybody willing to send enough requests. An empty configured token means uploads are off
    entirely -- a service that accepts APKs from anyone is a way to get a hostile one onto the
    phone that trusts this URL.
    """
    if not UPLOAD_TOKEN:
        abort(503, "Uploads are disabled: WGTUN_UPLOAD_TOKEN is not set.")

    header = request.headers.get("Authorization", "")
    presented = header[7:] if header.startswith("Bearer ") else ""
    if not secrets.compare_digest(presented, UPLOAD_TOKEN):
        abort(401, "Bad or missing upload token.")


def releases():
    """Every stored release, newest first.

    Sorted by versionCode rather than by name or upload time: names sort lexically, so 0.10.0
    would land before 0.7.0, and upload time reorders itself if an old build is ever re-pushed.
    """
    found = []
    for blob in bucket().list_blobs(prefix="apk/"):
        name = blob.name.removeprefix("apk/")
        match = APK_NAME.match(name)
        if not match:
            continue
        meta = blob.metadata or {}
        found.append(
            {
                "file": name,
                "version": match.group(1),
                "commit": match.group(2),
                "versionCode": int(meta.get("versionCode", 0)),
                "sha256": meta.get("sha256", ""),
                "size": blob.size or 0,
                "uploaded": (blob.time_created or datetime.now(timezone.utc)).isoformat(),
            }
        )
    found.sort(key=lambda r: (r["versionCode"], r["uploaded"]), reverse=True)
    return found


def absolute(path):
    """A URL for this service, forced to https in production."""
    root = request.url_root
    if IS_PRODUCTION and root.startswith("http://"):
        root = "https://" + root[7:]
    return root.rstrip("/") + path


# -- reading -----------------------------------------------------------------------------


@app.route("/health")
def health():
    return jsonify(status="ok", bucket=BUCKET_NAME, uploads=bool(UPLOAD_TOKEN))


@app.route("/")
def index():
    items = releases()
    rows = "\n".join(
        f"""      <tr>
        <td><a href="/download/{r['file']}">{r['version']}</a></td>
        <td class="mono">{r['commit']}</td>
        <td>{r['versionCode']}</td>
        <td>{r['size'] / 1024 / 1024:.1f} MiB</td>
        <td>{r['uploaded'][:16].replace('T', ' ')}</td>
      </tr>"""
        for r in items
    )
    empty = "" if items else '      <tr><td colspan="5">No releases yet.</td></tr>'

    return Response(HTML.format(rows=rows or empty, count=len(items)), mimetype="text/html")


@app.route("/current")
def current():
    """Stable link to the newest build. This is what Obtainium and bookmarks point at."""
    items = releases()
    if not items:
        abort(404, "No releases yet.")
    return redirect(f"/download/{items[0]['file']}", code=302)


@app.route("/current.json")
def current_json():
    items = releases()
    if not items:
        abort(404, "No releases yet.")
    newest = dict(items[0])
    newest["url"] = absolute(f"/download/{newest['file']}")
    return jsonify(newest)


@app.route("/download/<path:name>")
def download(name):
    """Streams the APK.

    Proxied rather than redirected to a signed URL: the link stays stable and never expires,
    which matters for something an update checker revisits on its own schedule.
    """
    if not APK_NAME.match(name):
        abort(404)

    blob = bucket().blob(f"apk/{name}")
    if not blob.exists():
        abort(404)

    return Response(
        blob.download_as_bytes(),
        mimetype=APK_CONTENT_TYPE,
        headers={
            "Content-Disposition": f'attachment; filename="{name}"',
            # Immutable: a given file name is one specific build, forever.
            "Cache-Control": "public, max-age=31536000, immutable",
        },
    )


# -- writing -----------------------------------------------------------------------------


@app.route("/upload", methods=["POST"])
def upload():
    """Accepts one signed APK from the build machine.

    Expects a bearer token, the file as ``apk``, and ``versionCode`` as a form field -- the
    version name and commit are read back out of the file name, so there is one source for them.
    """
    require_token()

    uploaded = request.files.get("apk")
    if uploaded is None:
        abort(400, "No file part named 'apk'.")

    name = os.path.basename(uploaded.filename or "")
    match = APK_NAME.match(name)
    if not match:
        abort(
            400,
            "File name must be wg-tun-<version>-<commit>-arm64.apk, "
            f"got {name!r}.",
        )

    data = uploaded.read(MAX_UPLOAD_BYTES + 1)
    if len(data) > MAX_UPLOAD_BYTES:
        abort(413, "Larger than the upload limit.")
    if not data.startswith(ZIP_MAGIC):
        abort(400, "That is not an APK: no ZIP header.")

    version_code = request.form.get("versionCode", "0")
    if not version_code.isdigit():
        abort(400, "versionCode must be a number.")

    digest = hashlib.sha256(data).hexdigest()

    blob = bucket().blob(f"apk/{name}")
    blob.metadata = {
        "version": match.group(1),
        "commit": match.group(2),
        "versionCode": version_code,
        "sha256": digest,
    }
    blob.upload_from_string(data, content_type=APK_CONTENT_TYPE)

    return jsonify(
        file=name,
        version=match.group(1),
        commit=match.group(2),
        versionCode=int(version_code),
        sha256=digest,
        size=len(data),
        url=absolute(f"/download/{name}"),
    ), 201


HTML = """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>wg-tun releases</title>
  <style>
    :root {{ color-scheme: light dark; }}
    body {{ font-family: system-ui, sans-serif; margin: 0 auto; max-width: 46rem;
            padding: 2rem 1rem; line-height: 1.5; }}
    h1 {{ font-size: 1.4rem; margin-bottom: 0.25rem; }}
    p.sub {{ margin-top: 0; opacity: 0.7; font-size: 0.9rem; }}
    .current {{ display: inline-block; margin: 1rem 0 1.5rem; padding: 0.6rem 1.1rem;
                border-radius: 0.5rem; background: #1f3a5f; color: #fff;
                text-decoration: none; font-weight: 600; }}
    table {{ border-collapse: collapse; width: 100%; font-size: 0.92rem; }}
    th, td {{ text-align: left; padding: 0.45rem 0.6rem;
              border-bottom: 1px solid color-mix(in srgb, currentColor 15%, transparent); }}
    th {{ font-weight: 600; opacity: 0.7; font-size: 0.8rem; text-transform: uppercase;
          letter-spacing: 0.04em; }}
    .mono {{ font-family: ui-monospace, monospace; opacity: 0.75; }}
    footer {{ margin-top: 2rem; font-size: 0.82rem; opacity: 0.6; }}
  </style>
</head>
<body>
  <h1>wg-tun releases</h1>
  <p class="sub">WireGuard over wstunnel &mdash; {count} build(s)</p>

  <a class="current" href="/current">Download latest</a>

  <table>
    <thead>
      <tr><th>Version</th><th>Commit</th><th>Code</th><th>Size</th><th>Uploaded</th></tr>
    </thead>
    <tbody>
{rows}
    </tbody>
  </table>

  <footer>
    Signed with the project's own key &mdash; Android refuses an update signed with any other,
    so a replaced file cannot install over what you already have.
  </footer>
</body>
</html>
"""


if __name__ == "__main__":
    app.run(host="0.0.0.0", port=int(os.environ.get("PORT", 8080)), debug=not IS_PRODUCTION)
