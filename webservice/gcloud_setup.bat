@echo off
setlocal enabledelayedexpansion

echo ========================================
echo Google Cloud Setup - wg-tun Releases
echo ========================================
echo.

REM Konfiguration -- gleiches Projekt und gleiche Registry wie tk-calendar-webservice,
REM aber ein eigener Cloud-Run-Dienst und ein eigener Bucket.
set PROJECT_ID=tk-calendar-webservice
set REGION=europe-west3
set REPO_NAME=tk-calendar-repo
set SERVICE_NAME=wgtun-releases
set BUCKET=wgtun-releases
set TOKEN_SECRET=wgtun-upload-token

echo Current configuration:
echo   Project ID: %PROJECT_ID%
echo   Region:     %REGION%
echo   Repository: %REPO_NAME%
echo   Service:    %SERVICE_NAME%
echo   Bucket:     gs://%BUCKET%
echo.

echo [1/6] Setting Google Cloud project...
gcloud config set project %PROJECT_ID%
if %ERRORLEVEL% NEQ 0 (
    echo [ERROR] Failed to set project!
    pause
    exit /b 1
)
echo.

echo [2/6] Enabling APIs...
gcloud services enable cloudbuild.googleapis.com artifactregistry.googleapis.com run.googleapis.com storage.googleapis.com secretmanager.googleapis.com
echo.

echo [3/6] Creating Artifact Registry repository (skipped if it exists)...
gcloud artifacts repositories describe %REPO_NAME% --location=%REGION% >nul 2>&1
if %ERRORLEVEL% NEQ 0 (
    gcloud artifacts repositories create %REPO_NAME% --repository-format=docker --location=%REGION% --description="Container images"
) else (
    echo   Repository %REPO_NAME% already exists.
)
echo.

echo [4/6] Creating storage bucket (skipped if it exists)...
gcloud storage buckets describe gs://%BUCKET% >nul 2>&1
if %ERRORLEVEL% NEQ 0 (
    REM Uniform access, kein oeffentlicher Direktzugriff: Downloads laufen ueber den Dienst,
    REM damit die URL stabil bleibt und der Bucket nicht auflistbar ist.
    gcloud storage buckets create gs://%BUCKET% --location=%REGION% --uniform-bucket-level-access
) else (
    echo   Bucket gs://%BUCKET% already exists.
)
echo.

echo [5/6] Creating upload token in Secret Manager...
gcloud secrets describe %TOKEN_SECRET% >nul 2>&1
if %ERRORLEVEL% NEQ 0 (
    REM Zufaelliges Token, nirgends im Klartext abgelegt ausser hier einmal auf dem Bildschirm.
    for /f "delims=" %%T in ('powershell -NoProfile -Command "[Convert]::ToBase64String((1..32 ^| ForEach-Object { Get-Random -Max 256 }))"') do set TOKEN=%%T
    echo !TOKEN!| gcloud secrets create %TOKEN_SECRET% --data-file=- --replication-policy=automatic
    echo.
    echo   ================================================================
    echo   UPLOAD TOKEN -- jetzt notieren, es wird nicht wieder angezeigt:
    echo.
    echo   !TOKEN!
    echo.
    echo   Auf dem Build-Rechner ablegen als wgtun-upload.properties
    echo   im Projektwurzelverzeichnis:
    echo       uploadUrl=https://SERVICE-URL
    echo       uploadToken=!TOKEN!
    echo   ================================================================
) else (
    echo   Secret %TOKEN_SECRET% already exists -- keeping it.
)
echo.

echo [6/6] Granting the Cloud Run service account access...
for /f "delims=" %%P in ('gcloud projects describe %PROJECT_ID% --format^="value(projectNumber)"') do set PROJECT_NUMBER=%%P
set RUN_SA=%PROJECT_NUMBER%-compute@developer.gserviceaccount.com
echo   Service account: %RUN_SA%

gcloud storage buckets add-iam-policy-binding gs://%BUCKET% --member=serviceAccount:%RUN_SA% --role=roles/storage.objectAdmin
gcloud secrets add-iam-policy-binding %TOKEN_SECRET% --member=serviceAccount:%RUN_SA% --role=roles/secretmanager.secretAccessor
echo.

echo ========================================
echo Setup complete
echo ========================================
echo.
echo Naechster Schritt: gcloud_build.bat
echo.
pause
