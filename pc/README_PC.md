# TFT-Overlay-PC (Windows 10/11 — 100% Offline GGUF)

> Signed by **tele:@ShinFein888**

Phiên bản **bóng nổi cho PC/Laptop chơi Đấu Trường Chân Lý (TFT PC)**, chạy trực tiếp file `tft-qwen3-0.6b-q8_0.gguf` có sẵn trong thư mục `Downloads` của bạn (tốc độ 40–120 tok/s trên laptop Windows).

## 1. Chạy ngay trong 1 cú click (Cách nhanh nhất)

1. Mở thư mục `pc/` và nhấp đúp vào file **`run_tft_pc.bat`**.
2. Lần đầu chạy, script sẽ tự cài thư viện OCR (`rapidocr-onnxruntime`, `mss`, `Pillow`) và tải sẵn **`llama-server.exe`** bản Windows x64 chính thức từ `ggml-org/llama.cpp`.
3. Ứng dụng tự động tìm thấy file `Downloads\tft-qwen3-0.6b-q8_0.gguf` của bạn — không cần cấu hình rườm rà!

## 2. Hoặc tải file `.exe` độc lập (không cần cài Python)

- Khi push code lên GitHub, workflow **`.github/workflows/build-pc-exe.yml`** sẽ tự động đóng gói sẵn bộ **`TFT-Overlay-PC-Windows-x64.zip`** (gồm `TFT-Overlay-PC.exe` + `llama_bin/llama-server.exe`) trong tab **Actions → Artifacts**.
- Hoặc tự đóng gói trên máy tính bằng cách nhấp đúp `pc\build_pc_exe.bat`.

## 3. Cách dùng trong trận TFT PC & An toàn với Vanguard

- Mở **TFT PC** → vào **Cài đặt Hình ảnh (Video)** → chọn chế độ **Không viền (Borderless)** để bóng nổi hiển thị mượt đè trên màn hình game.
- **`F8`**: Chụp nhanh 4 vùng màn hình TFT → OCR song song → AI phân tích tiếng Việt + `PlanValidator`.
- **`F9`**: Thu gọn thành bóng nổi avatar cún / mở rộng bảng HUD.
- **An toàn với Riot Vanguard**: Ứng dụng chỉ chụp ảnh màn hình (`mss`, giống OBS) và đăng ký phím tắt Win32 `RegisterHotKey`, tuyệt đối không đọc bộ nhớ game, không inject DLL, không tự bấm chuột.
