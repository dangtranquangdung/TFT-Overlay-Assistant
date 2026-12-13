@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

echo ====================================================================
echo   TFT-Overlay-PC (Windows 10/11 Offline GGUF)  ^|  tele:@ShinFein888
echo ====================================================================
echo.

where python >nul 2>nul
if errorlevel 1 (
    echo [LOI] May chua cai Python 3. Hay cai Python 3.10+ roi chay lai!
    pause
    exit /b 1
)

echo [1/3] Kiem tra va cai thu vien OCR + chup man hinh (chi mat 1 lan dau)...
python -m pip install --quiet --upgrade pip
python -m pip install --quiet -r requirements.txt
if errorlevel 1 (
    echo [LOI] Khong cai duoc thu vien Python. Kiem tra ket noi mang lan dau!
    pause
    exit /b 1
)

if not exist "llama_bin\llama-server.exe" (
    echo [2/3] Dang tai ban llama-server.exe Windows x64 chinh thuc tu ggml-org/llama.cpp...
    powershell -NoProfile -ExecutionPolicy Bypass -Command ^
      "$ProgressPreference = 'SilentlyContinue'; " ^
      "$rel = Invoke-RestMethod 'https://api.github.com/repos/ggml-org/llama.cpp/releases/latest'; " ^
      "$asset = $rel.assets | Where-Object { $_.name -match 'bin-win-cpu-x64\.zip$' } | Select-Object -First 1; " ^
      "if (-not $asset) { $asset = $rel.assets | Where-Object { $_.name -match 'bin-win-avx2-x64\.zip$' } | Select-Object -First 1 }; " ^
      "if (-not $asset) { throw 'Khong tim thay goi bin-win-cpu-x64.zip trong release llama.cpp' }; " ^
      "New-Item -ItemType Directory -Force -Path 'llama_bin' | Out-Null; " ^
      "$zipPath = Join-Path $PWD 'llama_bin\llama.zip'; " ^
      "Invoke-WebRequest -Uri $asset.browser_download_url -OutFile $zipPath; " ^
      "Expand-Archive -Path $zipPath -DestinationPath 'llama_bin' -Force; " ^
      "Remove-Item $zipPath -Force"
    if errorlevel 1 (
        echo [CANH BAO] Chua tai duoc llama-server.exe tu dong. Ban van co the dung Gemini Cloud trong Cai dat.
    )
) else (
    echo [2/3] Da co san llama_bin\llama-server.exe Offline.
)

echo [3/3] Dang mo bong noi TFT-Overlay-PC (nhan F8 de phan tich, F9 de thu gon)...
start "" pythonw tft_pc_overlay.py
if errorlevel 1 (
    python tft_pc_overlay.py
)
endlocal
