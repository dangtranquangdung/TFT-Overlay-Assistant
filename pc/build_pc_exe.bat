@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

echo [1/2] Cai dat PyInstaller va thu vien can thiet...
python -m pip install --quiet -r requirements.txt pyinstaller

echo [2/2] Dang dong goi TFT-Overlay-PC.exe (kem avatar_coach.jpg)...
python -m PyInstaller --noconfirm --clean --onefile --windowed ^
  --name "TFT-Overlay-PC" ^
  --add-data "avatar_coach.jpg;." ^
  --collect-all rapidocr_onnxruntime ^
  tft_pc_overlay.py

if errorlevel 1 (
    echo [LOI] Dong goi .exe that bai!
    pause
    exit /b 1
)

if exist "llama_bin\llama-server.exe" (
    xcopy /E /I /Y "llama_bin" "dist\llama_bin" >nul
)

echo.
echo ====================================================================
echo   THANH CONG! File chay nam tai: pc\dist\TFT-Overlay-PC.exe
echo ====================================================================
pause
endlocal
