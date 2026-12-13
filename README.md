# TFT-Overlay-Assistant (Android 100% Offline llama.cpp)

> Signed by **tele:@ShinFein888**

Ứng dụng Android bóng nổi (Floating Overlay) hỗ trợ phân tích ván đấu **Đấu Trường Chân Lý Mobile (TFT Mobile)** và **Hỏi đáp nhanh TFT Set 19** theo thời gian thực — tích hợp trực tiếp **llama.cpp C++/JNI** chạy **100% offline trên arm64-v8a** không cần mạng hay Termux/server ngoài.

## 1. Tạo nhanh toàn bộ cây thư mục trên Windows

```powershell
python make_tft_app.py
cd TFT-Overlay-Assistant
```

## 2. Tự động build file .apk trên GitHub Actions

```bash
git init
git add .
git commit -m "feat: integrate native llama.cpp JNI offline engine (arm64-v8a)"
git branch -M main
git remote add origin https://github.com/<USERNAME>/TFT-Overlay-Assistant.git
git push -u origin main
```

Workflow `.github/workflows/build-apk.yml` sẽ tự cài đặt **JDK 17**, **Android SDK 35**, **NDK 27.2.12479018** và **CMake 3.22.1**, tự tạo `gradlew` nếu thiếu, tải `llama.cpp` qua `FetchContent`, biên dịch `libllama_jni.so` (`arm64-v8a`) và upload `app/build/outputs/apk/debug/app-debug.apk` lên mục **GitHub Artifacts**.

## 3. Sử dụng Offline trên điện thoại Android

1. Chép file `tft-qwen3-0.6b-q8_0.gguf` vào thư mục `Download` trên điện thoại.
2. Mở ứng dụng **TFT Overlay Assistant** -> bấm **Chọn file Model (.gguf)** -> chọn file trong `Download`.
3. Điều chỉnh thanh **Số luồng CPU (`n_threads`)** (mặc định `4`) và bấm **Nạp Model vào RAM**.
4. Bấm **Khởi chạy TFT Overlay**, mở game **TFT Mobile** và dùng 100% offline không cần Wi-Fi/4G!
