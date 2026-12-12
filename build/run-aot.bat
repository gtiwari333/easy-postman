@echo off
rem Run EasyPostman with a JDK startup cache.
rem
rem - JDK 25+: trains/uses the AOT cache (JEP 483/514).
rem - JDK 17-24: trains/uses a dynamic CDS archive (JDK 13+).
rem
rem The first run trains the cache; close EasyPostman normally so the JVM can
rem write it. Later runs reuse it. The cache is tied to the JAR path and its
rem timestamp, so it is regenerated when the JAR changes.
rem
rem Usage:
rem   build\run-aot.bat [app arguments...]
rem
rem Environment:
rem   EASY_POSTMAN_JAR        override the fat JAR path
rem   EASY_POSTMAN_JAVA_OPTS  extra JVM options (whitespace-separated)
rem   JAVA_HOME               JDK to use (defaults to java on PATH)
setlocal EnableExtensions

set "ROOT=%~dp0.."
set "JAR=%EASY_POSTMAN_JAR%"
if not defined JAR (
    for %%f in ("%ROOT%\easy-postman-app\target\easy-postman-*.jar") do set "JAR=%%~ff"
)
if not defined JAR (
    echo EasyPostman JAR not found.
    echo Build it first: mvn -pl easy-postman-app -am -DskipTests clean package
    echo Or set EASY_POSTMAN_JAR=C:\path\to\easy-postman.jar
    exit /b 1
)
if not exist "%JAR%" (
    echo EasyPostman JAR not found: %JAR%
    exit /b 1
)

if defined JAVA_HOME (
    set "JAVA=%JAVA_HOME%\bin\java.exe"
) else (
    set "JAVA=java"
)
"%JAVA%" -version >nul 2>&1
if errorlevel 1 (
    echo java not found. Set JAVA_HOME or put a JDK 17+ on PATH.
    exit /b 1
)

set "VERSION_FILE=%TEMP%\easy-postman-java-version-%RANDOM%.txt"
"%JAVA%" -XshowSettings:properties -version 2>&1 | findstr /C:"java.specification.version =" > "%VERSION_FILE%"
for /f "usebackq tokens=2 delims==" %%v in ("%VERSION_FILE%") do set "SPEC=%%v"
del /q "%VERSION_FILE%" >nul 2>&1
set "SPEC=%SPEC: =%"
for /f "tokens=1 delims=." %%f in ("%SPEC%") do set "FEATURE=%%f"
if not defined FEATURE (
    echo Unable to determine the Java version.
    exit /b 1
)

for %%A in ("%JAR%") do (
    set "JAR_SIZE=%%~zA"
    set "JAR_TIME=%%~tA"
)
set "CACHE_ROOT=%LOCALAPPDATA%\EasyPostman\cache"
if not defined LOCALAPPDATA set "CACHE_ROOT=%TEMP%\EasyPostman\cache"
set "CACHE_DIR=%CACHE_ROOT%\startup-cache-jdk%FEATURE%"
if not exist "%CACHE_DIR%" mkdir "%CACHE_DIR%" >nul 2>&1

set "MODE=aot"
set "CACHE_FILE=%CACHE_DIR%\easy-postman.aot"
if %FEATURE% LSS 25 (
    set "MODE=cds"
    set "CACHE_FILE=%CACHE_DIR%\easy-postman.jsa"
)

set "FINGERPRINT_VALUE=%JAR%;%JAR_SIZE%;%JAR_TIME%;%SPEC%"
set "FINGERPRINT_FILE=%CACHE_DIR%\fingerprint"
set "PENDING_FILE=%CACHE_DIR%\fingerprint.pending"
set "OLD_FINGERPRINT="
if exist "%FINGERPRINT_FILE%" set /p OLD_FINGERPRINT=<"%FINGERPRINT_FILE%"

if exist "%CACHE_FILE%" if "%OLD_FINGERPRINT%"=="%FINGERPRINT_VALUE%" goto :use_cache

if exist "%CACHE_FILE%" del /q "%CACHE_FILE%" >nul 2>&1
if exist "%FINGERPRINT_FILE%" del /q "%FINGERPRINT_FILE%" >nul 2>&1
> "%PENDING_FILE%" echo %FINGERPRINT_VALUE%

if "%MODE%"=="aot" (
    echo EasyPostman: first run trains the AOT startup cache with JDK %SPEC%.
) else (
    echo EasyPostman: first run trains the CDS startup archive with JDK %SPEC%.
)
echo EasyPostman: close the app normally when you are done so the cache can be written.

if "%MODE%"=="aot" (
    "%JAVA%" %EASY_POSTMAN_JAVA_OPTS% -XX:AOTCacheOutput="%CACHE_FILE%" -jar "%JAR%" %*
) else (
    "%JAVA%" %EASY_POSTMAN_JAVA_OPTS% -XX:ArchiveClassesAtExit="%CACHE_FILE%" -jar "%JAR%" %*
)
set "STATUS=%ERRORLEVEL%"

if not "%STATUS%"=="0" goto :train_failed
if not exist "%CACHE_FILE%" goto :train_failed
move /y "%PENDING_FILE%" "%FINGERPRINT_FILE%" >nul
echo EasyPostman: %MODE% startup cache created: %CACHE_FILE%
exit /b %STATUS%

:train_failed
if exist "%PENDING_FILE%" del /q "%PENDING_FILE%" >nul 2>&1
echo EasyPostman: startup cache was not created ^(exit %STATUS%^); the next run will retry.
exit /b %STATUS%

:use_cache
echo EasyPostman: using %MODE% startup cache: %CACHE_FILE%
if "%MODE%"=="aot" (
    "%JAVA%" %EASY_POSTMAN_JAVA_OPTS% -XX:AOTCache="%CACHE_FILE%" -XX:AOTMode=auto -jar "%JAR%" %*
) else (
    "%JAVA%" %EASY_POSTMAN_JAVA_OPTS% -XX:SharedArchiveFile="%CACHE_FILE%" -Xshare:auto -jar "%JAR%" %*
)
exit /b %ERRORLEVEL%
