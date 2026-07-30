@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"

echo ========================================
echo Google Cloud Setup - wg-tun Releases
echo ========================================
echo.

REM ---------------------------------------------------------------------------
REM Eigenes Projekt, bewusst getrennt von tk-calendar-webservice: getrennte
REM Abrechnung, getrennte Rechte, und ein Fehlgriff hier kann den Kalender nicht
REM mitreissen.
REM
REM PROJECT_ID ist WELTWEIT eindeutig. Ist der Name vergeben -- auch von einem
REM fremden Konto -- schlaegt Schritt 1 fehl; dann hier einen anderen eintragen.
REM ---------------------------------------------------------------------------
set PROJECT_ID=wg-tun-releases
set PROJECT_NAME=wg-tun Releases
set REGION=europe-west3
set REPO_NAME=wgtun-repo
set SERVICE_NAME=wgtun-releases
set BUCKET=%PROJECT_ID%-apk
set TOKEN_SECRET=wgtun-upload-token
set RUN_SA_NAME=wgtun-run

echo Current configuration:
echo   Project ID: %PROJECT_ID%
echo   Region:     %REGION%
echo   Repository: %REPO_NAME%
echo   Service:    %SERVICE_NAME%
echo   Bucket:     gs://%BUCKET%
echo.

echo [1/8] Creating project...
call gcloud projects describe %PROJECT_ID% >nul 2>&1
if %ERRORLEVEL% NEQ 0 (
    call gcloud projects create %PROJECT_ID% --name="%PROJECT_NAME%"
    if !ERRORLEVEL! NEQ 0 (
        echo.
        echo [ERROR] Projekt konnte nicht angelegt werden.
        echo.
        echo   Haeufigster Grund: die ID ist weltweit schon vergeben.
        echo   Dann oben PROJECT_ID aendern, z.B. %PROJECT_ID%-%RANDOM%
        echo.
        pause
        exit /b 1
    )
) else (
    echo   Project %PROJECT_ID% already exists.
)
call gcloud config set project %PROJECT_ID%
echo.

echo [2/8] Linking billing account...
REM Ohne Abrechnung laesst sich Cloud Run nicht deployen. Bei genau einem offenen
REM Konto wird es automatisch genommen, sonst hier die ID eintragen.
for /f "delims=" %%B in ('gcloud billing accounts list --filter^="open=true" --format^="value(name.basename())" 2^>nul') do set BILLING=%%B
if "!BILLING!"=="" (
    echo [ERROR] Kein offenes Abrechnungskonto gefunden.
    echo   gcloud billing accounts list
    pause
    exit /b 1
)
echo   Billing account: !BILLING!
call gcloud billing projects link %PROJECT_ID% --billing-account=!BILLING!
if %ERRORLEVEL% NEQ 0 (
    echo [ERROR] Verknuepfung fehlgeschlagen.
    pause
    exit /b 1
)
echo.

echo [3/8] Enabling APIs (dauert beim ersten Mal ein bis zwei Minuten)...
REM compute ist dabei, weil Cloud Build in neuen Projekten das
REM Compute-Standarddienstkonto benutzt -- ohne die API existiert es nicht.
call gcloud services enable ^
    cloudbuild.googleapis.com ^
    artifactregistry.googleapis.com ^
    run.googleapis.com ^
    storage.googleapis.com ^
    secretmanager.googleapis.com ^
    compute.googleapis.com
if %ERRORLEVEL% NEQ 0 (
    echo [ERROR] APIs konnten nicht aktiviert werden.
    pause
    exit /b 1
)
echo.

echo [4/8] Creating Artifact Registry repository...
call gcloud artifacts repositories describe %REPO_NAME% --location=%REGION% >nul 2>&1
if %ERRORLEVEL% NEQ 0 (
    call gcloud artifacts repositories create %REPO_NAME% --repository-format=docker --location=%REGION% --description="wg-tun release webservice images"
) else (
    echo   Repository %REPO_NAME% already exists.
)
echo.

echo [5/8] Creating storage bucket...
REM Uniform access und kein oeffentlicher Direktzugriff: Downloads laufen ueber
REM den Dienst, damit die URL stabil bleibt und der Bucket nicht auflistbar ist.
call gcloud storage buckets describe gs://%BUCKET% >nul 2>&1
if %ERRORLEVEL% NEQ 0 (
    call gcloud storage buckets create gs://%BUCKET% --project=%PROJECT_ID% --location=%REGION% --uniform-bucket-level-access
    if !ERRORLEVEL! NEQ 0 (
        echo [ERROR] Bucket-Name vergeben. Oben BUCKET aendern.
        pause
        exit /b 1
    )
) else (
    echo   Bucket gs://%BUCKET% already exists.
)
echo.

echo [6/8] Creating runtime service account...
REM Eigenes Dienstkonto statt des Standardkontos: der Dienst braucht genau zwei
REM Rechte, und die sollen nicht an einem Konto haengen, das alles darf.
set RUN_SA=%RUN_SA_NAME%@%PROJECT_ID%.iam.gserviceaccount.com
call gcloud iam service-accounts describe %RUN_SA% >nul 2>&1
if %ERRORLEVEL% NEQ 0 (
    call gcloud iam service-accounts create %RUN_SA_NAME% --display-name="wg-tun release service"
) else (
    echo   Service account already exists.
)
echo   Runtime SA: %RUN_SA%
echo.

echo [7/8] Creating upload token in Secret Manager...
REM Ueber eine Datei statt ueber eine Pipe, und das aus zwei Gruenden, die beide
REM einmal zugeschlagen haben:
REM
REM   - Ein `for /f` mit escaptem ^| innerhalb eines if-Blocks wird von cmd anders
REM     geparst als ausserhalb. Die Variable blieb leer, und `echo !LEER!| gcloud`
REM     hat daraufhin "ECHO ist eingeschaltet (ON)." ins Secret geschrieben. Der
REM     Aufruf meldete Erfolg. Get-Random -Count braucht keine Pipe.
REM   - `echo x|` haengt ein CRLF an. Ein Token mit Zeilenende vergleicht sich
REM     nicht mit einem ohne. [Console]::Out.Write schreibt ohne.
set TOKEN_FILE=%TEMP%\wgtun-token-%RANDOM%.tmp
call gcloud secrets describe %TOKEN_SECRET% >nul 2>&1
if %ERRORLEVEL% NEQ 0 (
    powershell -NoProfile -Command "[Console]::Out.Write([Convert]::ToBase64String([byte[]](Get-Random -Count 32 -Maximum 256)))" > "%TOKEN_FILE%"
    for %%S in ("%TOKEN_FILE%") do set TOKEN_BYTES=%%~zS
    if "!TOKEN_BYTES!" NEQ "44" (
        echo [ERROR] Token-Erzeugung fehlgeschlagen: !TOKEN_BYTES! statt 44 Bytes.
        del "%TOKEN_FILE%" 2>nul
        pause
        exit /b 1
    )
    call gcloud secrets create %TOKEN_SECRET% --data-file="%TOKEN_FILE%" --replication-policy=automatic
    set /p TOKEN=<"%TOKEN_FILE%"
    del "%TOKEN_FILE%" 2>nul
    set TOKEN_IS_NEW=1
) else (
    echo   Secret %TOKEN_SECRET% already exists -- keeping it.
    set TOKEN_IS_NEW=0
)
echo.

echo [8/8] Granting permissions...
for /f "delims=" %%P in ('gcloud projects describe %PROJECT_ID% --format^="value(projectNumber)"') do set PROJECT_NUMBER=%%P
set BUILD_SA=!PROJECT_NUMBER!-compute@developer.gserviceaccount.com
echo   Build SA:   !BUILD_SA!

REM Der Dienst selbst: Objekte im Bucket, und das Token lesen. Sonst nichts.
call gcloud storage buckets add-iam-policy-binding gs://%BUCKET% --member=serviceAccount:%RUN_SA% --role=roles/storage.objectAdmin >nul
call gcloud secrets add-iam-policy-binding %TOKEN_SECRET% --member=serviceAccount:%RUN_SA% --role=roles/secretmanager.secretAccessor >nul

REM Cloud Build: Image schieben, deployen, und dabei als Laufzeitkonto auftreten.
call gcloud projects add-iam-policy-binding %PROJECT_ID% --member=serviceAccount:!BUILD_SA! --role=roles/artifactregistry.writer --condition=None >nul
call gcloud projects add-iam-policy-binding %PROJECT_ID% --member=serviceAccount:!BUILD_SA! --role=roles/run.admin --condition=None >nul
call gcloud projects add-iam-policy-binding %PROJECT_ID% --member=serviceAccount:!BUILD_SA! --role=roles/logging.logWriter --condition=None >nul
call gcloud iam service-accounts add-iam-policy-binding %RUN_SA% --member=serviceAccount:!BUILD_SA! --role=roles/iam.serviceAccountUser >nul
echo   Done.
echo.

echo ========================================
echo Setup complete
echo ========================================
echo.
if "!TOKEN_IS_NEW!"=="1" (
    echo   ================================================================
    echo   UPLOAD TOKEN -- jetzt notieren, es wird nicht wieder angezeigt:
    echo.
    echo   !TOKEN!
    echo.
    echo   ================================================================
    echo.
) else (
    echo   Token unveraendert. Neues erzeugen mit:
    echo       gcloud secrets versions add %TOKEN_SECRET% --data-file=-
    echo.
)
echo Naechster Schritt: gcloud_build.bat
echo.
pause
