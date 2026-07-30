@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"

echo ========================================
echo wg-tun Releases - Local Build and Deploy
echo ========================================
echo.

REM ---------------------------------------------------------------------------
REM Baut lokal, schiebt das Image in die Artifact Registry und deployt.
REM
REM Der uebliche Weg hier, und nicht nur aus Gewohnheit: Cloud Build kostet ab
REM der ersten Minute, sobald in cloudbuild.yaml ein machineType steht -- das
REM Gratiskontingent gilt nur fuer den Standardrechner. Lokal bauen kostet gar
REM nichts, nutzt den Docker-Cache und faellt nicht ueber die Rechte des
REM Cloud-Build-Dienstkontos.
REM
REM cloudbuild.yaml bleibt als Alternative liegen, falls mal kein Docker da ist.
REM ---------------------------------------------------------------------------
set PROJECT_ID=wg-tun-releases
set REGION=europe-west3
set REPO_NAME=wgtun-repo
set IMAGE_NAME=wgtun-releases
set SERVICE_NAME=wgtun-releases
set BUCKET=wg-tun-releases-apk
set TOKEN_SECRET=wgtun-upload-token
set RUN_SA=wgtun-run@%PROJECT_ID%.iam.gserviceaccount.com

set IMAGE=%REGION%-docker.pkg.dev/%PROJECT_ID%/%REPO_NAME%/%IMAGE_NAME%:latest

echo Image: %IMAGE%
echo.

echo [1/5] Setting project...
call gcloud config set project %PROJECT_ID%
if %ERRORLEVEL% NEQ 0 (
    echo [ERROR] Failed to set project!
    pause
    exit /b 1
)
echo.

echo [2/5] Configuring Docker credentials for Artifact Registry...
REM Idempotent -- traegt einen Credential-Helper in ~/.docker/config.json ein.
call gcloud auth configure-docker %REGION%-docker.pkg.dev --quiet
if %ERRORLEVEL% NEQ 0 (
    echo [ERROR] Docker-Authentifizierung fehlgeschlagen!
    pause
    exit /b 1
)
echo.

echo [3/5] Building image...
docker build -f Dockerfile.cloudrun -t %IMAGE% .
if %ERRORLEVEL% NEQ 0 (
    echo.
    echo [ERROR] Build failed!
    echo   Laeuft Docker Desktop?
    pause
    exit /b 1
)
echo.

echo [4/5] Pushing image...
docker push %IMAGE%
if %ERRORLEVEL% NEQ 0 (
    echo.
    echo [ERROR] Push failed!
    echo   Repository vorhanden? gcloud_setup.bat schon gelaufen?
    pause
    exit /b 1
)
echo.

echo [5/5] Deploying to Cloud Run...
REM Das Token kommt als Secret-Referenz herein, steht also nicht in der
REM Dienstkonfiguration und in keinem Log. Der Dienst laeuft unter wgtun-run,
REM nicht unter dem Standardkonto.
call gcloud run deploy %SERVICE_NAME% ^
  --image %IMAGE% ^
  --platform managed ^
  --region %REGION% ^
  --allow-unauthenticated ^
  --port 8080 ^
  --memory 512Mi ^
  --cpu 1 ^
  --timeout 300 ^
  --min-instances 0 ^
  --max-instances 5 ^
  --concurrency 80 ^
  --service-account %RUN_SA% ^
  --set-env-vars="FLASK_ENV=production,TZ=Europe/Berlin,WGTUN_BUCKET=%BUCKET%" ^
  --set-secrets="WGTUN_UPLOAD_TOKEN=%TOKEN_SECRET%:latest"

if %ERRORLEVEL% NEQ 0 (
    echo.
    echo [ERROR] Deploy failed!
    pause
    exit /b 1
)
echo.

echo ========================================
echo Service URL
echo ========================================
echo.
call gcloud run services describe %SERVICE_NAME% --region %REGION% --format "value(status.url)"
echo.
echo Diese URL in wgtun-upload.properties als uploadUrl eintragen.
echo.
pause
