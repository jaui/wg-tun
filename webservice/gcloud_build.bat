@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"

echo ========================================
echo Google Cloud Build - wg-tun Releases
echo ========================================
echo.

REM Eigenes Projekt -- muss zu gcloud_setup.bat passen.
set PROJECT_ID=wg-tun-releases
set REGION=europe-west3
set REPO_NAME=wgtun-repo
set IMAGE_NAME=wgtun-releases
set SERVICE_NAME=wgtun-releases

echo Current configuration:
echo   Project ID: %PROJECT_ID%
echo   Region:     %REGION%
echo   Repository: %REPO_NAME%
echo   Image:      %IMAGE_NAME%
echo.

echo [1/3] Setting Google Cloud project...
call gcloud config set project %PROJECT_ID%
if %ERRORLEVEL% NEQ 0 (
    echo [ERROR] Failed to set project!
    pause
    exit /b 1
)
echo.

if not exist Dockerfile.cloudrun (
    echo [ERROR] Dockerfile.cloudrun nicht gefunden!
    echo Aktuelles Verzeichnis: %CD%
    pause
    exit /b 1
)

echo [2/3] Building and deploying via cloudbuild.yaml...
echo.

REM Baut, pusht und deployt in einem Schritt. Das Upload-Token kommt aus Secret Manager
REM und steht deshalb in keinem Build-Log.
call gcloud builds submit --config cloudbuild.yaml --substitutions TAG_NAME=manual

if %ERRORLEVEL% NEQ 0 (
    echo.
    echo [ERROR] Build failed!
    echo.
    echo Troubleshooting:
    echo   1. gcloud_setup.bat schon gelaufen?
    echo   2. Projekt %PROJECT_ID% vorhanden und mit Abrechnung verknuepft?
    echo   3. Repository vorhanden: %REPO_NAME%
    echo   4. Bucket-Name in cloudbuild.yaml (_BUCKET) passend zu gcloud_setup.bat?
    echo.
    pause
    exit /b 1
)
echo.

echo [3/3] Done. Service URL:
echo.
call gcloud run services describe %SERVICE_NAME% --region %REGION% --format "value(status.url)"
echo.

echo ========================================
echo Naechste Schritte
echo ========================================
echo.
echo 1. URL oben in wgtun-upload.properties eintragen (Projektwurzel):
echo        uploadUrl=https://...
echo        uploadToken=...
echo.
echo 2. Hochladen:
echo        gradlew :app:uploadRelease
echo.
echo 3. Am Telefon /current aufrufen, oder in Obtainium die URL
echo    als "HTML" -Quelle eintragen.
echo.
pause
