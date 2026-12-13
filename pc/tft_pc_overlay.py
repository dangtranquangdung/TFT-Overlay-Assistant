#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
TFT-Overlay-PC — Trợ lý Bóng nổi ĐTCL cho Windows PC / Laptop (100% Offline GGUF)
- Chạy trên màn hình game TFT PC chế độ Không viền (Borderless / Windowed).
- An toàn với Riot Vanguard: chỉ chụp màn hình (mss) + OCR cục bộ + cửa sổ nổi,
  KHÔNG đọc RAM game, KHÔNG inject DLL, KHÔNG tự bấm chuột.
- Phím tắt toàn cục chuẩn Win32 RegisterHotKey:
    F8 : Chụp 4 vùng màn hình & Phân tích vòng này
    F9 : Thu gọn / Mở rộng bóng nổi nhanh

Signed by: tele:@ShinFein888
"""

from __future__ import annotations

import atexit
import ctypes
try:
    from ctypes import wintypes
except ImportError:
    wintypes = None  # type: ignore
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import queue
import re
import subprocess
import sys
import threading
import time
try:
    import tkinter as tk
    from tkinter import filedialog, messagebox
except ImportError:
    tk = None  # type: ignore
    filedialog = None  # type: ignore
    messagebox = None  # type: ignore
from typing import Any

try:
    import requests
except ImportError:
    requests = None  # type: ignore

try:
    from PIL import Image, ImageDraw, ImageTk
except ImportError:
    Image = None  # type: ignore
    ImageDraw = None  # type: ignore
    ImageTk = None  # type: ignore

try:
    import mss
except ImportError:
    mss = None  # type: ignore

try:
    from rapidocr_onnxruntime import RapidOCR
except ImportError:
    RapidOCR = None  # type: ignore


APP_TITLE = "Trợ lý AI ĐTCL PC"
AUTHOR_SIGNATURE = "tele:@ShinFein888"

# Bảng màu chuẩn Midnight Navy (Xanh đen) / Charcoal Slate (Xanh than) + Đỏ điểm nhấn
C_BG_DEEP = "#070D19"
C_BG_PANEL = "#0E1A2C"
C_BG_SUB = "#091323"
C_BG_INPUT = "#060D1A"
C_BORDER = "#243B5C"
C_TEXT = "#EEF4FA"
C_TEXT_SUB = "#8EA6C4"
C_SKY = "#38BDF8"
C_SKY_SOFT = "#7DD3FC"
C_BLUE_BTN = "#2563EB"
C_BLUE_ACTIVE = "#163054"
C_RED_BTN = "#2E1019"
C_RED_BADGE = "#7F1D1D"
C_RED_TEXT = "#FEE2E2"
C_RED_ACCENT = "#DC2626"
C_TEAL_BADGE = "#0F3A3A"
C_TEAL_TEXT = "#CCFBF1"
C_LEVEL_BADGE = "#1E3A8A"
C_LEVEL_TEXT = "#DBEAFE"
C_GOLD_TEXT = "#E2C07D"
C_TRANSPARENT_KEY = "#010203"

TASK_MODES = [
    ("full", "Toàn bộ", 260),
    ("economy", "Kinh tế", 72),
    ("augment", "Lõi nâng", 96),
    ("item_holder", "Cầm đồ", 110),
]

KNOWLEDGE_QA_SYSTEM_PROMPT = (
    "Bạn là chuyên gia TFT Set 19. Trả lời ngắn gọn, chính xác bằng tiếng Việt."
)

SYSTEM_PROMPTS = {
    "full": (
        "Bạn là huấn luyện viên TFT Set 19 cấp Thách Đấu, điều khiển tool tự chơi. "
        "Đọc trạng thái và chỉ trả lời đúng một object JSON theo yêu cầu.\n"
        "QUY TẮC BẮT BUỘC: Viết toàn bộ suy luận bên trong <think>...</think> và trường reason "
        "100% bằng tiếng Việt có dấu, ngắn gọn (tuyệt đối không viết câu tiếng Anh). "
        "Không bán tướng đã khóa hoặc đang cầm đồ, tối đa 3 trang bị/tướng, chỉ dùng tướng có trên sân/hàng chờ/cửa hàng.\n"
        "Định dạng JSON bắt buộc:\n"
        '{"action":"SAVE|LEVEL|ROLL","buy":["..."],"sell":["..."],"in_out":"Vào: ... | Ra: ...",'
        '"carry":"...","items":["Trang bị -> Tướng"],"front":["..."],"reason":"ghi chú chiến thuật ngắn tiếng Việt"}'
    ),
    "economy": (
        'Bạn là huấn luyện viên TFT Set 19. Suy luận <think> và trả lời 100% tiếng Việt, '
        'chỉ xuất JSON gọn: {"action":"SAVE|LEVEL|ROLL","reason":"lý do ngắn tiếng Việt"}'
    ),
    "augment": (
        'Bạn là huấn luyện viên TFT Set 19. Suy luận <think> và trả lời 100% tiếng Việt, '
        'chỉ xuất JSON gọn: {"pick":"Tên lõi","reason":"lý do ngắn tiếng Việt"}'
    ),
    "item_holder": (
        'Bạn là huấn luyện viên TFT Set 19. Suy luận <think> và trả lời 100% tiếng Việt, '
        'chỉ xuất JSON gọn: {"holder":"Tên tướng","items":["Trang bị 1"],"reason":"lý do ngắn tiếng Việt"}'
    ),
}


def get_app_base_dir() -> Path:
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent


def get_resource_path(filename: str) -> Path:
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        candidate = Path(sys._MEIPASS) / filename  # type: ignore[attr-defined]
        if candidate.exists():
            return candidate
    local = get_app_base_dir() / filename
    if local.exists():
        return local
    fallback = get_app_base_dir().parent / "app" / "src" / "main" / "res" / "drawable" / filename
    return fallback


def auto_detect_gguf_path() -> str:
    downloads = Path.home() / "Downloads"
    preferred = downloads / "tft-qwen3-0.6b-q8_0.gguf"
    if preferred.exists():
        return str(preferred)
    for folder in (get_app_base_dir(), downloads):
        if folder.exists():
            matches = sorted(folder.glob("*.gguf"))
            if matches:
                return str(matches[0])
    return str(preferred)


def load_settings() -> dict[str, Any]:
    defaults: dict[str, Any] = {
        "ai_mode": "local_offline",
        "gguf_path": auto_detect_gguf_path(),
        "local_endpoint": "http://127.0.0.1:8080/v1/chat/completions",
        "cpu_threads": min(8, max(4, (os.cpu_count() or 8) // 2)),
        "context_size": 2048,
        "gemini_api_key": "",
        "gemini_model": "gemini-2.5-flash",
        "locked_units": "",
        "temperature": 0.2,
        "max_tokens": 260,
        "latency_alert_ms": 3000,
        "show_thinking": False,
    }
    cfg_path = get_app_base_dir() / "tft_pc_settings.json"
    if cfg_path.exists():
        try:
            loaded = json.loads(cfg_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                defaults.update(loaded)
        except Exception:
            pass
    if not defaults.get("gguf_path") or not Path(str(defaults["gguf_path"])).exists():
        detected = auto_detect_gguf_path()
        if Path(detected).exists():
            defaults["gguf_path"] = detected
    return defaults


def save_settings(settings: dict[str, Any]) -> None:
    cfg_path = get_app_base_dir() / "tft_pc_settings.json"
    try:
        cfg_path.write_text(json.dumps(settings, ensure_ascii=False, indent=2), encoding="utf-8")
    except Exception:
        pass


def normalize_unit_name(raw: str) -> str:
    text = re.sub(r"\([^)]*\)", " ", raw)
    text = re.sub(r"[1-3][*★]", " ", text)
    text = re.sub(r"[^\w\s']", " ", text, flags=re.UNICODE)
    return re.sub(r"\s+", " ", text).strip().lower()


def split_after_think_tag(raw_text: str) -> tuple[str | None, str]:
    close_match = re.search(r"</think>", raw_text, flags=re.IGNORECASE)
    if close_match:
        before = raw_text[: close_match.start()]
        open_match = re.search(r"<think>", before, flags=re.IGNORECASE)
        think_body = before[open_match.end() :].strip() if open_match else before.strip()
        after = raw_text[close_match.end() :]
        after = re.sub(r"```json", "", after, flags=re.IGNORECASE).replace("```", "").strip()
        return (think_body or None), after

    open_match = re.search(r"<think>", raw_text, flags=re.IGNORECASE)
    if open_match:
        brace_idx = raw_text.find("{", open_match.end())
        if brace_idx > open_match.end():
            think_body = raw_text[open_match.end() : brace_idx].strip()
            clean = raw_text[brace_idx:].replace("```", "").strip()
            return (think_body or None), clean

    cleaned = re.sub(r"```json", "", raw_text, flags=re.IGNORECASE).replace("```", "").strip()
    return None, cleaned


def extract_json_object(raw: str) -> dict[str, Any]:
    _, clean = split_after_think_tag(raw)
    start = clean.find("{")
    end = clean.rfind("}")
    if start < 0 or end <= start:
        raise ValueError(f"Phản hồi AI không chứa JSON hợp lệ: {clean[:160]}")
    return json.loads(clean[start : end + 1])


def normalize_action(value: str) -> str:
    upper = str(value or "SAVE").strip().upper()
    if "ROLL" in upper or "XOAY" in upper:
        return "ROLL"
    if "LEVEL" in upper or "UP" in upper or "LEN CAP" in upper:
        return "LEVEL"
    return "SAVE"


def format_action_vn(action: str) -> str:
    if action == "ROLL":
        return "XOAY CỬA HÀNG (ROLL)"
    if action == "LEVEL":
        return "LÊN CẤP"
    return "GIỮ TIỀN"


def parse_string_list(obj: dict[str, Any], key: str) -> list[str]:
    val = obj.get(key)
    if isinstance(val, list):
        return [str(x).strip() for x in val if str(x).strip()]
    if isinstance(val, str):
        return [
            item.strip()
            for item in re.split(r"[,;|]", val)
            if item.strip() and item.strip().lower() != "none"
        ]
    return []


def format_in_out(val: Any) -> str:
    if val is None:
        return "Giữ nguyên đội hình hiện tại"
    if isinstance(val, dict):
        ins = format_in_out(val.get("in"))
        outs = format_in_out(val.get("out"))
        return f"Vào: {ins} | Ra: {outs}"
    if isinstance(val, list):
        items = [str(x).strip() for x in val if str(x).strip()]
        return ", ".join(items) if items else "Giữ nguyên"
    txt = str(val).strip()
    return txt or "Giữ nguyên"


def parse_tft_advice(raw_content: str, task_mode: str) -> dict[str, Any]:
    data = extract_json_object(raw_content)
    reason = str(data.get("reason") or "").strip() or "Ưu tiên giữ máu và tối ưu lợi tức."

    if task_mode == "economy":
        action = normalize_action(str(data.get("action", "SAVE")))
        return {
            "action": action,
            "buy": [],
            "sell": [],
            "in_out": "Chế độ Kinh tế gọn (SAVE / LEVEL / ROLL)",
            "carry": "Không đổi",
            "items": [],
            "front": [],
            "reason": reason,
            "task_mode": task_mode,
            "compact_headline": f"KINH TẾ: {format_action_vn(action)}",
        }
    if task_mode == "augment":
        pick = str(data.get("pick") or data.get("augment") or "Chọn lõi hợp đội hình").strip()
        return {
            "action": "SAVE",
            "buy": [],
            "sell": [],
            "in_out": "Chế độ Chọn lõi gọn",
            "carry": pick,
            "items": [],
            "front": [],
            "reason": reason,
            "task_mode": task_mode,
            "compact_headline": f"CHỌN LÕI: {pick}",
        }
    if task_mode == "item_holder":
        holder = str(data.get("holder") or data.get("carry") or "Chưa rõ tướng cầm đồ").strip()
        items = parse_string_list(data, "items")
        return {
            "action": "SAVE",
            "buy": [],
            "sell": [],
            "in_out": "Chế độ Cầm đồ tạm gọn",
            "carry": holder,
            "items": items,
            "front": [],
            "reason": reason,
            "task_mode": task_mode,
            "compact_headline": f"CẦM ĐỒ: {holder}",
        }

    action = normalize_action(str(data.get("action", "SAVE")))
    in_out_raw = data.get("in_out", data.get("in/out", data.get("inOut")))
    return {
        "action": action,
        "buy": parse_string_list(data, "buy"),
        "sell": parse_string_list(data, "sell"),
        "in_out": format_in_out(in_out_raw),
        "carry": str(data.get("carry") or "").strip() or "Chưa xác định",
        "items": parse_string_list(data, "items"),
        "front": parse_string_list(data, "front"),
        "reason": reason,
        "task_mode": "full",
        "compact_headline": None,
    }


def parse_item_assignment(instruction: str) -> tuple[str, list[str]] | None:
    parts = re.split(r"->|→", instruction, maxsplit=1)
    if len(parts) == 2:
        items_str, target = parts[0].strip(), parts[1].strip()
        if target and items_str:
            items = [x.strip() for x in re.split(r"[+,&]", items_str) if x.strip()]
            return target, items
    colon = instruction.split(":", 1)
    if len(colon) == 2:
        target, items_str = colon[0].strip(), colon[1].strip()
        if target and items_str:
            items = [x.strip() for x in re.split(r"[+,&]", items_str) if x.strip()]
            return target, items
    return None


def validate_tft_plan(
    advice: dict[str, Any],
    ocr_state: dict[str, Any],
    locked_units_csv: str,
) -> dict[str, Any]:
    """PlanValidator chuẩn 1:1 với bản Android: chặn bán carry/tướng có đồ, giới hạn <=3 đồ/tướng, kiểm tra in/out."""
    warnings: list[str] = []
    if advice.get("task_mode") != "full":
        return {"original": advice, "filtered": dict(advice), "warnings": warnings}

    locked_keys = {
        normalize_unit_name(u)
        for u in re.split(r"[,;|]", locked_units_csv or "")
        if normalize_unit_name(u)
    }

    board_units = ocr_state.get("board_units") or []
    shop_units = ocr_state.get("shop_units") or []

    equipped_map: dict[str, list[str]] = {}
    owned_keys: set[str] = set()
    for u in board_units:
        k = normalize_unit_name(u.get("name", ""))
        if not k:
            continue
        owned_keys.add(k)
        equipped_map.setdefault(k, []).extend(u.get("items") or [])
        if u.get("locked"):
            locked_keys.add(k)

    available_keys = set(owned_keys)
    for s in shop_units:
        k = normalize_unit_name(s)
        if k:
            available_keys.add(k)
    for b in advice.get("buy") or []:
        k = normalize_unit_name(b)
        if k:
            available_keys.add(k)

    # Rule 1: Chặn bán tướng khóa hoặc đang cầm đồ
    filtered_sell: list[str] = []
    for sell_name in advice.get("sell") or []:
        key = normalize_unit_name(sell_name)
        held = equipped_map.get(key, [])
        is_locked = key in locked_keys
        if is_locked and held:
            warnings.append(f"Chặn bán '{sell_name}': tướng đang bị khóa và cầm {len(held)} trang bị.")
        elif is_locked:
            warnings.append(f"Chặn bán '{sell_name}': tướng nằm trong danh sách khóa (locked).")
        elif held:
            warnings.append(f"Chặn bán '{sell_name}': tướng đang cầm trang bị ({', '.join(held)}).")
        else:
            filtered_sell.append(sell_name)

    # Rule 2: Tối đa 3 trang bị mỗi tướng
    item_counts = {k: len(v) for k, v in equipped_map.items()}
    filtered_items: list[str] = []
    for instr in advice.get("items") or []:
        parsed = parse_item_assignment(instr)
        if not parsed:
            filtered_items.append(instr)
            continue
        target_name, new_items = parsed
        tkey = normalize_unit_name(target_name)
        cur = item_counts.get(tkey, 0)
        rem = max(0, 3 - cur)
        if cur + len(new_items) > 3:
            warnings.append(
                f"Quá 3 trang bị cho '{target_name}' (đang có {cur} món, AI gán thêm {len(new_items)} món)."
            )
            if rem > 0:
                kept = new_items[:rem]
                filtered_items.append(f"{' + '.join(kept)} -> {target_name}")
                item_counts[tkey] = cur + len(kept)
        else:
            filtered_items.append(instr)
            item_counts[tkey] = cur + len(new_items)

    # Rule 3: Lọc tên tướng không có thật trong in_out (khi OCR đã đọc được sân/shop)
    filtered_in_out = advice.get("in_out", "Giữ nguyên")
    if available_keys and filtered_in_out:
        in_m = re.search(r"(?:Vào|Vao|In)\s*:\s*([^|;\n]+)", filtered_in_out, flags=re.IGNORECASE)
        out_m = re.search(r"(?:Ra|Out)\s*:\s*([^|;\n]+)", filtered_in_out, flags=re.IGNORECASE)
        if in_m or out_m:
            skip_words = {"không đổi", "giữ nguyên", "none", ""}
            parts_out: list[str] = []
            if in_m:
                valid_in = []
                for cand in [x.strip() for x in re.split(r"[,/]", in_m.group(1)) if x.strip()]:
                    if cand.lower() in skip_words:
                        continue
                    if normalize_unit_name(cand) in available_keys:
                        valid_in.append(cand)
                    else:
                        warnings.append(f"Loại bỏ '{cand}' ở mục Vào: không có trên sân/hàng chờ/shop.")
                parts_out.append("Vào: " + (", ".join(valid_in) if valid_in else "Giữ nguyên"))
            if out_m:
                valid_out = []
                for cand in [x.strip() for x in re.split(r"[,/]", out_m.group(1)) if x.strip()]:
                    if cand.lower() in skip_words:
                        continue
                    if normalize_unit_name(cand) in owned_keys:
                        valid_out.append(cand)
                    else:
                        warnings.append(f"Loại bỏ '{cand}' ở mục Ra: không có trên sân đấu hiện tại.")
                parts_out.append("Ra: " + (", ".join(valid_out) if valid_out else "Giữ nguyên"))
            filtered_in_out = " | ".join(parts_out)

    filtered = dict(advice)
    filtered["sell"] = filtered_sell
    filtered["items"] = filtered_items
    filtered["in_out"] = filtered_in_out
    return {"original": advice, "filtered": filtered, "warnings": warnings}


class LlamaServerManager:
    """Quản lý tiến trình llama-server.exe chạy nền 100% offline trên Windows (zero-compile)."""

    def __init__(self) -> None:
        self._proc: subprocess.Popen[bytes] | None = None
        self._active_model: str = ""
        self._active_threads: int = 0
        self._lock = threading.Lock()
        atexit.register(self.stop)

    def find_server_binary(self) -> Path | None:
        base = get_app_base_dir()
        candidates = [
            base / "llama_bin" / "llama-server.exe",
            base / "llama-server.exe",
            base.parent / "pc" / "llama_bin" / "llama-server.exe",
        ]
        for c in candidates:
            if c.exists():
                return c
        return None

    def is_healthy(self, endpoint: str) -> bool:
        base_url = endpoint.split("/v1/")[0].rstrip("/")
        try:
            res = requests.get(f"{base_url}/health", timeout=1.2)
            return res.status_code == 200
        except Exception:
            return False

    def ensure_running(
        self,
        gguf_path: str,
        threads: int,
        ctx_size: int,
        endpoint: str,
        status_cb: Any = None,
    ) -> None:
        with self._lock:
            # Nếu người dùng đã chạy sẵn llama-server trên cổng 8080 với đúng model -> tái sử dụng luôn
            if self.is_healthy(endpoint) and (
                self._proc is None or (self._active_model == gguf_path and self._active_threads == threads)
            ):
                return

            model_file = Path(gguf_path)
            if not model_file.exists():
                raise FileNotFoundError(
                    f"Không tìm thấy file model GGUF tại: {gguf_path}. "
                    "Hãy bấm Cài đặt -> Chọn file .gguf (ví dụ trong thư mục Downloads)."
                )

            binary = self.find_server_binary()
            if binary is None:
                raise FileNotFoundError(
                    "Chưa thấy llama-server.exe trong thư mục llama_bin/. "
                    "Hãy chạy file run_tft_pc.bat 1 lần để tự tải bản llama.cpp Windows chính thức."
                )

            self._stop_unlocked()
            if status_cb:
                status_cb(f"Đang nạp {model_file.name} vào RAM ({threads} luồng CPU)...")

            creation_flags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
            cmd = [
                str(binary),
                "-m",
                str(model_file),
                "--host",
                "127.0.0.1",
                "--port",
                "8080",
                "-t",
                str(max(1, min(16, int(threads)))),
                "-c",
                str(max(512, min(8192, int(ctx_size)))),
                "--cache-prompt",
            ]
            self._proc = subprocess.Popen(
                cmd,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                creationflags=creation_flags,
            )
            self._active_model = gguf_path
            self._active_threads = threads

            deadline = time.monotonic() + 25.0
            while time.monotonic() < deadline:
                if self._proc.poll() is not None:
                    raise RuntimeError("llama-server.exe tự dừng khi nạp model. Kiểm tra file .gguf hoặc RAM trống.")
                if self.is_healthy(endpoint):
                    return
                time.sleep(0.35)
            raise TimeoutError("Hết thời gian chờ llama-server.exe khởi động (25 giây).")

    def _stop_unlocked(self) -> None:
        if self._proc is not None:
            try:
                self._proc.terminate()
                self._proc.wait(timeout=3)
            except Exception:
                try:
                    self._proc.kill()
                except Exception:
                    pass
            self._proc = None

    def stop(self) -> None:
        with self._lock:
            self._stop_unlocked()


class ScreenOcrPc:
    """Chụp 4 vùng màn hình TFT PC (16:9 Borderless) bằng mss và chạy RapidOCR song song."""

    def __init__(self) -> None:
        self._ocr = None
        self._ocr_lock = threading.Lock()

    def _get_ocr(self) -> Any:
        if RapidOCR is None:
            raise RuntimeError(
                "Chưa cài rapidocr-onnxruntime. Hãy chạy run_tft_pc.bat để cài tự động."
            )
        with self._ocr_lock:
            if self._ocr is None:
                self._ocr = RapidOCR()
            return self._ocr

    def _recognize_pil(self, img: Image.Image) -> str:
        ocr = self._get_ocr()
        result, _ = ocr(img)
        if not result:
            return ""
        return "\n".join(str(item[1]).strip() for item in result if len(item) >= 2 and str(item[1]).strip())

    def capture_and_ocr(self, locked_units_csv: str) -> dict[str, Any]:
        if mss is None:
            raise RuntimeError("Chưa cài thư viện mss. Hãy chạy run_tft_pc.bat để cài tự động.")

        t0 = time.perf_counter()
        with mss.mss() as sct:
            monitor = sct.monitors[1]  # Màn hình chính chạy game TFT PC
            shot = sct.grab(monitor)
            full_img = Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")

        # Thu về chiều rộng tối đa 1280px giúp RapidOCR xử lý cực nhanh (~180-280ms)
        if full_img.width > 1280:
            ratio = 1280.0 / full_img.width
            full_img = full_img.resize(
                (1280, max(360, int(full_img.height * ratio))),
                Image.Resampling.BILINEAR,
            )

        w, h = full_img.size
        # 4 vùng tỷ lệ chuẩn giao diện TFT PC (16:9)
        crops = {
            "top_hud": full_img.crop((int(w * 0.20), 0, int(w * 0.80), int(h * 0.11))),
            "items": full_img.crop((0, int(h * 0.22), int(w * 0.14), int(h * 0.74))),
            "board": full_img.crop((int(w * 0.14), int(h * 0.16), int(w * 0.86), int(h * 0.79))),
            "shop": full_img.crop((int(w * 0.14), int(h * 0.79), int(w * 0.88), h)),
        }

        texts: dict[str, str] = {}
        with ThreadPoolExecutor(max_workers=4) as pool:
            futs = {name: pool.submit(self._recognize_pil, crop) for name, crop in crops.items()}
            for name, fut in futs.items():
                try:
                    texts[name] = fut.result()
                except Exception:
                    texts[name] = ""

        top_hud = texts.get("top_hud", "")
        items_txt = texts.get("items", "")
        board_txt = texts.get("board", "")
        shop_txt = texts.get("shop", "")

        stage_m = re.search(r"\b([1-8]-[1-7])\b", top_hud)
        stage = stage_m.group(1) if stage_m else "Không rõ"

        hp_m = re.search(r"(?:HP|Máu|Mau)\s*[:=]?\s*(\d{1,3})", f"{top_hud} {board_txt}", flags=re.I)
        if hp_m:
            hp = hp_m.group(1)
        else:
            nums = [int(x) for x in re.findall(r"\b(\d{1,3})\b", top_hud) if 1 <= int(x) <= 100]
            hp = str(nums[-1]) if nums else "Không rõ"

        gold_m = re.search(r"(?:Gold|Vàng|Vang)\s*[:=]?\s*(\d{1,3})", f"{shop_txt} {top_hud}", flags=re.I)
        if gold_m:
            gold = gold_m.group(1)
        else:
            gnums = [int(x) for x in re.findall(r"\b(\d{1,3})\b", shop_txt) if 0 <= int(x) <= 150]
            gold = str(gnums[0]) if gnums else "Không rõ"

        lvl_m = re.search(r"(?:Lv\.?|Level|Cấp|Cap)\s*(\d{1,2})", f"{shop_txt} {top_hud}", flags=re.I)
        level = lvl_m.group(1) if lvl_m else "Không rõ"

        shop_units = []
        for line in shop_txt.splitlines():
            clean = line.strip()
            if (
                3 <= len(clean) <= 24
                and any(ch.isalpha() for ch in clean)
                and not clean.lower().startswith(("lv", "xp", "refresh", "đổi lại", "mua kn"))
            ):
                unit_name = re.sub(r"\s+\d+$", "", clean).strip()
                if unit_name and unit_name not in shop_units:
                    shop_units.append(unit_name)
        shop_units = shop_units[:5]

        locked_lower = {u.strip().lower() for u in re.split(r"[,;|]", locked_units_csv or "") if u.strip()}
        board_units = []
        for line in board_txt.splitlines():
            clean = line.strip()
            if 3 <= len(clean) <= 42 and any(ch.isalpha() for ch in clean):
                items_m = re.search(r"\[([^\]]+)\]", clean)
                eq_items = (
                    [x.strip() for x in items_m.group(1).split(",") if x.strip()] if items_m else []
                )
                uname = re.sub(r"\[[^\]]+\]", "", clean)
                uname = re.sub(r"[1-3][*★]", "", uname).strip()
                if len(uname) >= 2:
                    board_units.append(
                        {"name": uname, "items": eq_items, "locked": uname.lower() in locked_lower}
                    )

        clean_items = " | ".join(x.strip() for x in items_txt.splitlines() if x.strip()) or "(Trống)"
        clean_board = " | ".join(x.strip() for x in board_txt.splitlines() if x.strip()) or "(Chưa nhận diện rõ)"
        clean_shop = ", ".join(shop_units) if shop_units else (
            " | ".join(x.strip() for x in shop_txt.splitlines() if x.strip()) or "(Chưa nhận diện rõ)"
        )

        prompt_lines = [
            f"Vòng đấu (Stage): {stage} | Máu (HP): {hp} | Vàng (Gold): {gold} | Cấp độ (Level): {level}",
            f"Sân đấu & Hàng chờ (Board/Bench): {clean_board}",
            f"Cửa hàng (Shop): {clean_shop}",
            f"Trang bị (Items): {clean_items}",
        ]
        if locked_units_csv.strip():
            prompt_lines.append(f"Tướng đang khóa (Locked carry/holder): {locked_units_csv.strip()}")

        ocr_ms = max(1, int((time.perf_counter() - t0) * 1000))
        return {
            "stage": stage,
            "hp": hp,
            "gold": gold,
            "level": level,
            "shop_units": shop_units,
            "board_units": board_units,
            "combined_prompt": "\n".join(prompt_lines),
            "ocr_ms": ocr_ms,
        }


class PcAiClient:
    """Gọi llama-server.exe 100% Offline (KV-Cache + mồi tiếng Việt) hoặc Gemini Cloud API."""

    def __init__(self, server_mgr: LlamaServerManager) -> None:
        self.server_mgr = server_mgr

    def _call_local_openai(
        self,
        system_prompt: str,
        user_prompt: str,
        settings: dict[str, Any],
        max_tokens: int,
        prime_vn_think: bool,
        status_cb: Any = None,
    ) -> tuple[str, int, float, int]:
        endpoint = str(settings.get("local_endpoint") or "http://127.0.0.1:8080/v1/chat/completions").strip()
        self.server_mgr.ensure_running(
            gguf_path=str(settings.get("gguf_path", "")),
            threads=int(settings.get("cpu_threads", 6)),
            ctx_size=int(settings.get("context_size", 2048)),
            endpoint=endpoint,
            status_cb=status_cb,
        )

        t0 = time.perf_counter()
        messages: list[dict[str, str]] = [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_prompt},
        ]
        payload: dict[str, Any] = {
            "model": Path(str(settings.get("gguf_path", "tft-qwen3-0.6b-q8_0.gguf"))).name,
            "messages": messages,
            "temperature": float(settings.get("temperature", 0.2)),
            "max_tokens": int(max_tokens),
            "top_k": 40,
            "top_p": 0.90,
            "min_p": 0.05,
            "repeat_penalty": 1.08,
            "cache_prompt": True,
        }
        if prime_vn_think:
            # Gửi yêu cầu kèm tiền tố suy luận tiếng Việt giúp Qwen3-0.6B giữ 100% tiếng Việt
            messages[1]["content"] = (
                user_prompt
                + "\n(Bắt đầu phần <think> bằng 'Phân tích:' và viết hoàn toàn bằng tiếng Việt có dấu.)"
            )

        resp = requests.post(endpoint, json=payload, timeout=45)
        resp.raise_for_status()
        data = resp.json()
        elapsed_ms = max(1, int((time.perf_counter() - t0) * 1000))

        content = data["choices"][0]["message"]["content"]
        timings = data.get("timings") or {}
        usage = data.get("usage") or {}
        comp_tokens = int(usage.get("completion_tokens") or timings.get("predicted_n") or 0)
        tok_s = float(timings.get("predicted_per_second") or 0.0)
        if tok_s <= 0.0 and comp_tokens > 0:
            tok_s = comp_tokens / (elapsed_ms / 1000.0)
        return content, comp_tokens, tok_s, elapsed_ms

    def _call_gemini_cloud(
        self,
        system_prompt: str,
        user_prompt: str,
        settings: dict[str, Any],
        max_tokens: int,
        expect_json: bool,
    ) -> tuple[str, int, float, int]:
        api_key = str(settings.get("gemini_api_key") or "").strip()
        if not api_key:
            raise ValueError("Chưa nhập Gemini API Key trong Cài đặt (hoặc chuyển sang AI Offline GGUF).")
        model = str(settings.get("gemini_model") or "gemini-2.5-flash").strip()
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
        gen_cfg: dict[str, Any] = {
            "temperature": float(settings.get("temperature", 0.2)),
            "maxOutputTokens": int(max_tokens),
        }
        if expect_json:
            gen_cfg["responseMimeType"] = "application/json"

        payload = {
            "systemInstruction": {"parts": [{"text": system_prompt}]},
            "contents": [{"role": "user", "parts": [{"text": user_prompt}]}],
            "generationConfig": gen_cfg,
        }
        t0 = time.perf_counter()
        resp = requests.post(
            url,
            headers={"Content-Type": "application/json", "x-goog-api-key": api_key},
            json=payload,
            timeout=45,
        )
        resp.raise_for_status()
        elapsed_ms = max(1, int((time.perf_counter() - t0) * 1000))
        data = resp.json()
        text = data["candidates"][0]["content"]["parts"][0]["text"]
        tokens = int((data.get("usageMetadata") or {}).get("candidatesTokenCount") or 0)
        tok_s = (tokens / (elapsed_ms / 1000.0)) if tokens > 0 else 0.0
        return text, tokens, tok_s, elapsed_ms

    def analyze_round(
        self,
        ocr_state: dict[str, Any],
        settings: dict[str, Any],
        task_mode: str,
        status_cb: Any = None,
    ) -> dict[str, Any]:
        base_max = int(settings.get("max_tokens", 260))
        cap_map = {m[0]: m[2] for m in TASK_MODES}
        eff_max = base_max if task_mode == "full" else min(base_max, cap_map.get(task_mode, 110))
        sys_prompt = SYSTEM_PROMPTS.get(task_mode, SYSTEM_PROMPTS["full"])

        if settings.get("ai_mode") == "cloud_gemini":
            raw, tokens, tok_s, ai_ms = self._call_gemini_cloud(
                sys_prompt, ocr_state["combined_prompt"], settings, eff_max, expect_json=True
            )
        else:
            raw, tokens, tok_s, ai_ms = self._call_local_openai(
                sys_prompt,
                ocr_state["combined_prompt"],
                settings,
                eff_max,
                prime_vn_think=True,
                status_cb=status_cb,
            )

        think_block, _ = split_after_think_tag(raw)
        advice = parse_tft_advice(raw, task_mode)
        validated = validate_tft_plan(advice, ocr_state, str(settings.get("locked_units", "")))
        return {
            "validated": validated,
            "thinking": think_block,
            "ocr_ms": ocr_state["ocr_ms"],
            "ai_ms": ai_ms,
            "tokens": tokens,
            "tok_s": tok_s,
            "max_tokens": eff_max,
        }

    def ask_question(
        self,
        question: str,
        settings: dict[str, Any],
        status_cb: Any = None,
    ) -> dict[str, Any]:
        eff_max = min(int(settings.get("max_tokens", 260)), 240)
        if settings.get("ai_mode") == "cloud_gemini":
            raw, tokens, tok_s, ai_ms = self._call_gemini_cloud(
                KNOWLEDGE_QA_SYSTEM_PROMPT, question, settings, eff_max, expect_json=False
            )
        else:
            raw, tokens, tok_s, ai_ms = self._call_local_openai(
                KNOWLEDGE_QA_SYSTEM_PROMPT,
                question,
                settings,
                eff_max,
                prime_vn_think=False,
                status_cb=status_cb,
            )
        think_block, clean = split_after_think_tag(raw)
        return {
            "answer": clean or raw,
            "thinking": think_block,
            "ai_ms": ai_ms,
            "tokens": tokens,
            "tok_s": tok_s,
        }


class Win32HotkeyThread(threading.Thread):
    """Đăng ký phím tắt toàn cục F8 / F9 bằng Win32 RegisterHotKey chuẩn (an toàn Vanguard)."""

    VK_F8 = 0x77
    VK_F9 = 0x78
    WM_HOTKEY = 0x0312
    WM_QUIT = 0x0012

    def __init__(self, event_queue: queue.Queue[str]) -> None:
        super().__init__(daemon=True)
        self._queue = event_queue
        self._thread_id: int | None = None

    def run(self) -> None:
        if os.name != "nt":
            return
        user32 = ctypes.windll.user32
        kernel32 = ctypes.windll.kernel32
        self._thread_id = kernel32.GetCurrentThreadId()
        user32.RegisterHotKey(None, 1, 0, self.VK_F8)
        user32.RegisterHotKey(None, 2, 0, self.VK_F9)
        msg = wintypes.MSG()
        try:
            while user32.GetMessageW(ctypes.byref(msg), None, 0, 0) != 0:
                if msg.message == self.WM_HOTKEY:
                    if msg.wParam == 1:
                        self._queue.put("analyze")
                    elif msg.wParam == 2:
                        self._queue.put("toggle_collapse")
        finally:
            user32.UnregisterHotKey(None, 1)
            user32.UnregisterHotKey(None, 2)

    def stop(self) -> None:
        if os.name == "nt" and self._thread_id is not None:
            try:
                ctypes.windll.user32.PostThreadMessageW(self._thread_id, self.WM_QUIT, 0, 0)
            except Exception:
                pass


def build_circular_avatar_tk(size: int, border_color: str = C_SKY) -> ImageTk.PhotoImage:
    """Cắt ảnh avatar_coach.jpg thành hình tròn mượt kèm viền xanh thép."""
    avatar_path = get_resource_path("avatar_coach.jpg")
    if avatar_path.exists():
        src = Image.open(avatar_path).convert("RGBA").resize((size, size), Image.Resampling.LANCZOS)
    else:
        src = Image.new("RGBA", (size, size), (22, 48, 84, 255))

    mask = Image.new("L", (size, size), 0)
    draw_mask = ImageDraw.Draw(mask)
    draw_mask.ellipse((2, 2, size - 3, size - 3), fill=255)

    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(src, (0, 0), mask)
    ring_draw = ImageDraw.Draw(out)
    ring_draw.ellipse((1, 1, size - 2, size - 2), outline=border_color, width=2)
    return ImageTk.PhotoImage(out)


class TftPcOverlayApp:
    def __init__(self) -> None:
        self.settings = load_settings()
        self.server_mgr = LlamaServerManager()
        self.ocr_engine = ScreenOcrPc()
        self.ai_client = PcAiClient(self.server_mgr)

        self.selected_task = "full"
        self.is_expanded = True
        self.is_settings_open = False
        self.is_qa_tab = False
        self.is_busy = False
        self.is_thinking_open = bool(self.settings.get("show_thinking", False))
        self.is_ocr_open = False
        self.showing_filtered = True
        self.latest_validated: dict[str, Any] | None = None
        self.latest_thinking: str | None = None

        self.hotkey_queue: queue.Queue[str] = queue.Queue()
        self.hotkey_thread = Win32HotkeyThread(self.hotkey_queue)

        self.root = tk.Tk()
        self.root.title(APP_TITLE)
        self.root.overrideredirect(True)
        self.root.attributes("-topmost", True)
        self.root.configure(bg=C_BG_DEEP)
        try:
            self.root.attributes("-alpha", 0.96)
        except Exception:
            pass

        self.avatar_small = build_circular_avatar_tk(38)
        self.avatar_bubble = build_circular_avatar_tk(56)

        self._drag_x = 0
        self._drag_y = 0
        self._drag_moved = False

        self._build_panel_ui()
        self._build_bubble_window()
        self._position_initial_windows()

        self.root.protocol("WM_DELETE_WINDOW", self.quit_app)
        self.hotkey_thread.start()
        self.root.after(120, self._poll_hotkeys)

    def _position_initial_windows(self) -> None:
        sw = self.root.winfo_screenwidth()
        panel_w = 376
        x = max(16, sw - panel_w - 24)
        self.root.geometry(f"{panel_w}x640+{x}+64")
        self.bubble_win.geometry(f"68x78+{max(16, sw - 92)}+120")
        self.bubble_win.withdraw()

    def _build_bubble_window(self) -> None:
        self.bubble_win = tk.Toplevel(self.root)
        self.bubble_win.overrideredirect(True)
        self.bubble_win.attributes("-topmost", True)
        self.bubble_win.configure(bg=C_TRANSPARENT_KEY)
        if os.name == "nt":
            try:
                self.bubble_win.attributes("-transparentcolor", C_TRANSPARENT_KEY)
            except Exception:
                pass

        container = tk.Frame(self.bubble_win, bg=C_TRANSPARENT_KEY)
        container.pack(fill="both", expand=True)

        self.bubble_img_lbl = tk.Label(
            container,
            image=self.avatar_bubble,
            bg=C_TRANSPARENT_KEY,
            cursor="hand2",
            bd=0,
        )
        self.bubble_img_lbl.pack(pady=(2, 0))

        self.bubble_badge = tk.Label(
            container,
            text="ĐTCL",
            bg=C_BG_DEEP,
            fg=C_SKY_SOFT,
            font=("Consolas", 8, "bold"),
            padx=6,
            pady=1,
            cursor="hand2",
        )
        self.bubble_badge.pack(pady=(1, 0))

        for widget in (self.bubble_img_lbl, self.bubble_badge):
            widget.bind("<ButtonPress-1>", self._on_bubble_down)
            widget.bind("<B1-Motion>", self._on_bubble_drag)
            widget.bind("<ButtonRelease-1>", self._on_bubble_up)

    def _on_bubble_down(self, event: tk.Event[Any]) -> None:
        self._drag_x = event.x_root - self.bubble_win.winfo_x()
        self._drag_y = event.y_root - self.bubble_win.winfo_y()
        self._drag_moved = False

    def _on_bubble_drag(self, event: tk.Event[Any]) -> None:
        nx = event.x_root - self._drag_x
        ny = event.y_root - self._drag_y
        if abs(nx - self.bubble_win.winfo_x()) > 4 or abs(ny - self.bubble_win.winfo_y()) > 4:
            self._drag_moved = True
        self.bubble_win.geometry(f"+{nx}+{ny}")

    def _on_bubble_up(self, _event: tk.Event[Any]) -> None:
        if not self._drag_moved:
            self.set_expanded(True)

    def _on_panel_down(self, event: tk.Event[Any]) -> None:
        self._drag_x = event.x_root - self.root.winfo_x()
        self._drag_y = event.y_root - self.root.winfo_y()

    def _on_panel_drag(self, event: tk.Event[Any]) -> None:
        nx = event.x_root - self._drag_x
        ny = event.y_root - self._drag_y
        self.root.geometry(f"+{nx}+{ny}")

    def _build_panel_ui(self) -> None:
        outer = tk.Frame(
            self.root,
            bg=C_BG_DEEP,
            highlightbackground=C_BORDER,
            highlightthickness=1,
            padx=10,
            pady=10,
        )
        outer.pack(fill="both", expand=True)

        # Header kéo được
        header = tk.Frame(outer, bg=C_BG_DEEP, cursor="fleur")
        header.pack(fill="x", pady=(0, 8))
        header.bind("<ButtonPress-1>", self._on_panel_down)
        header.bind("<B1-Motion>", self._on_panel_drag)

        av_lbl = tk.Label(header, image=self.avatar_small, bg=C_BG_DEEP, bd=0)
        av_lbl.pack(side="left", padx=(0, 8))
        av_lbl.bind("<ButtonPress-1>", self._on_panel_down)
        av_lbl.bind("<B1-Motion>", self._on_panel_drag)

        title_col = tk.Frame(header, bg=C_BG_DEEP)
        title_col.pack(side="left", fill="x", expand=True)
        lbl_title = tk.Label(
            title_col,
            text=APP_TITLE,
            bg=C_BG_DEEP,
            fg=C_TEXT,
            font=("Segoe UI", 11, "bold"),
            anchor="w",
        )
        lbl_title.pack(fill="x")
        lbl_sig = tk.Label(
            title_col,
            text=f"{AUTHOR_SIGNATURE}  ·  F8 Phân tích · F9 Thu gọn",
            bg=C_BG_DEEP,
            fg=C_SKY_SOFT,
            font=("Consolas", 8, "bold"),
            anchor="w",
        )
        lbl_sig.pack(fill="x")
        for w in (title_col, lbl_title, lbl_sig):
            w.bind("<ButtonPress-1>", self._on_panel_down)
            w.bind("<B1-Motion>", self._on_panel_drag)

        btn_cfg = tk.Button(
            header,
            text="Cài đặt",
            command=self.toggle_settings,
            bg="#112036",
            fg="#C8D8EC",
            activebackground="#1B3050",
            activeforeground=C_TEXT,
            bd=0,
            padx=8,
            pady=4,
            font=("Segoe UI", 8, "bold"),
            cursor="hand2",
        )
        btn_cfg.pack(side="left", padx=(4, 4))

        btn_min = tk.Button(
            header,
            text="—",
            command=lambda: self.set_expanded(False),
            bg="#112036",
            fg="#D8E5F4",
            activebackground="#1B3050",
            activeforeground=C_TEXT,
            bd=0,
            width=3,
            pady=4,
            font=("Segoe UI", 8, "bold"),
            cursor="hand2",
        )
        btn_min.pack(side="left", padx=(0, 4))

        btn_close = tk.Button(
            header,
            text="✕",
            command=self.quit_app,
            bg=C_RED_BTN,
            fg="#FCA5A5",
            activebackground=C_RED_ACCENT,
            activeforeground="#FFFFFF",
            bd=0,
            width=3,
            pady=4,
            font=("Segoe UI", 8, "bold"),
            cursor="hand2",
        )
        btn_close.pack(side="left")

        # 2 Tabs: Phân tích trận | Hỏi đáp nhanh
        tab_bar = tk.Frame(outer, bg=C_BG_INPUT, padx=3, pady=3)
        tab_bar.pack(fill="x", pady=(0, 8))
        self.btn_tab_analyze = tk.Button(
            tab_bar,
            text="Phân tích trận",
            command=lambda: self.switch_tab(False),
            bg="#172D4C",
            fg=C_TEXT,
            bd=0,
            pady=5,
            font=("Segoe UI", 9, "bold"),
            cursor="hand2",
        )
        self.btn_tab_analyze.pack(side="left", fill="x", expand=True, padx=(0, 2))

        self.btn_tab_qa = tk.Button(
            tab_bar,
            text="Hỏi đáp nhanh",
            command=lambda: self.switch_tab(True),
            bg=C_BG_INPUT,
            fg=C_TEXT_SUB,
            bd=0,
            pady=5,
            font=("Segoe UI", 9, "bold"),
            cursor="hand2",
        )
        self.btn_tab_qa.pack(side="left", fill="x", expand=True, padx=(2, 0))

        # Khu vực cài đặt (thu gọn mặc định)
        self.settings_frame = tk.Frame(outer, bg=C_BG_PANEL, padx=8, pady=8)
        self._build_settings_widgets()

        # Tab 1: Phân tích trận
        self.analyze_frame = tk.Frame(outer, bg=C_BG_DEEP)
        self.analyze_frame.pack(fill="both", expand=True)
        self._build_analyze_tab()

        # Tab 2: Hỏi đáp nhanh
        self.qa_frame = tk.Frame(outer, bg=C_BG_DEEP)
        self._build_qa_tab()

    def _build_settings_widgets(self) -> None:
        tk.Label(
            self.settings_frame,
            text="Cấu hình AI Offline (GGUF) & Khóa tướng",
            bg=C_BG_PANEL,
            fg=C_TEXT,
            font=("Segoe UI", 9, "bold"),
            anchor="w",
        ).pack(fill="x", pady=(0, 6))

        self.var_mode = tk.StringVar(value=str(self.settings.get("ai_mode", "local_offline")))
        mode_row = tk.Frame(self.settings_frame, bg=C_BG_PANEL)
        mode_row.pack(fill="x", pady=(0, 6))
        for val, text in (("local_offline", "Offline GGUF (llama-server)"), ("cloud_gemini", "Gemini Cloud")):
            tk.Radiobutton(
                mode_row,
                text=text,
                variable=self.var_mode,
                value=val,
                bg=C_BG_PANEL,
                fg=C_TEXT,
                selectcolor=C_BG_DEEP,
                activebackground=C_BG_PANEL,
                activeforeground=C_TEXT,
                font=("Segoe UI", 8),
            ).pack(side="left", padx=(0, 8))

        gguf_row = tk.Frame(self.settings_frame, bg=C_BG_PANEL)
        gguf_row.pack(fill="x", pady=(0, 4))
        self.ent_gguf = tk.Entry(
            gguf_row, bg=C_BG_INPUT, fg=C_TEXT, insertbackground=C_TEXT, bd=0, font=("Consolas", 8)
        )
        self.ent_gguf.insert(0, str(self.settings.get("gguf_path", "")))
        self.ent_gguf.pack(side="left", fill="x", expand=True, ipady=4, padx=(0, 4))
        tk.Button(
            gguf_row,
            text="Chọn .gguf",
            command=self._browse_gguf,
            bg="#163054",
            fg=C_SKY_SOFT,
            bd=0,
            padx=8,
            pady=4,
            font=("Segoe UI", 8, "bold"),
            cursor="hand2",
        ).pack(side="left")

        self.ent_locked = self._labeled_entry(
            self.settings_frame, "Khóa tướng (vd: Corki, Illaoi):", str(self.settings.get("locked_units", ""))
        )
        self.ent_threads = self._labeled_entry(
            self.settings_frame, "Số luồng CPU (khuyên 6 cho PC):", str(self.settings.get("cpu_threads", 6))
        )
        self.ent_api_key = self._labeled_entry(
            self.settings_frame, "Gemini API Key (nếu dùng Cloud):", str(self.settings.get("gemini_api_key", "")), show="*"
        )

        btn_row = tk.Frame(self.settings_frame, bg=C_BG_PANEL)
        btn_row.pack(fill="x", pady=(6, 0))
        tk.Button(
            btn_row,
            text="Lưu cấu hình",
            command=self._save_settings_from_ui,
            bg=C_BLUE_BTN,
            fg="#FFFFFF",
            bd=0,
            pady=5,
            font=("Segoe UI", 8, "bold"),
            cursor="hand2",
        ).pack(side="left", fill="x", expand=True, padx=(0, 4))
        tk.Button(
            btn_row,
            text="Nạp lại Model",
            command=self._preload_model_async,
            bg="#112036",
            fg=C_SKY_SOFT,
            bd=0,
            pady=5,
            font=("Segoe UI", 8, "bold"),
            cursor="hand2",
        ).pack(side="left", fill="x", expand=True, padx=(4, 0))

    def _labeled_entry(self, parent: tk.Widget, label: str, initial: str, show: str = "") -> tk.Entry:
        tk.Label(
            parent, text=label, bg=C_BG_PANEL, fg=C_TEXT_SUB, font=("Segoe UI", 8), anchor="w"
        ).pack(fill="x", pady=(2, 1))
        ent = tk.Entry(
            parent, bg=C_BG_INPUT, fg=C_TEXT, insertbackground=C_TEXT, bd=0, font=("Consolas", 8), show=show
        )
        ent.insert(0, initial)
        ent.pack(fill="x", ipady=4, pady=(0, 3))
        return ent

    def _browse_gguf(self) -> None:
        chosen = filedialog.askopenfilename(
            title="Chọn file model GGUF (tft-qwen3-0.6b-q8_0.gguf)",
            initialdir=str(Path.home() / "Downloads"),
            filetypes=[("GGUF Model", "*.gguf"), ("All files", "*.*")],
        )
        if chosen:
            self.ent_gguf.delete(0, tk.END)
            self.ent_gguf.insert(0, chosen)

    def _save_settings_from_ui(self) -> None:
        self.settings["ai_mode"] = self.var_mode.get()
        self.settings["gguf_path"] = self.ent_gguf.get().strip()
        self.settings["locked_units"] = self.ent_locked.get().strip()
        try:
            self.settings["cpu_threads"] = max(1, min(16, int(self.ent_threads.get().strip())))
        except Exception:
            self.settings["cpu_threads"] = 6
        self.settings["gemini_api_key"] = self.ent_api_key.get().strip()
        save_settings(self.settings)
        self.toggle_settings()
        self.lbl_status.config(
            text=f"Đã lưu cấu hình ({'Offline GGUF' if self.settings['ai_mode'] == 'local_offline' else 'Gemini Cloud'}, {self.settings['cpu_threads']} luồng)."
        )

    def _preload_model_async(self) -> None:
        self._save_settings_from_ui()
        if self.settings.get("ai_mode") != "local_offline":
            return

        def worker() -> None:
            try:
                self.server_mgr.ensure_running(
                    gguf_path=str(self.settings.get("gguf_path", "")),
                    threads=int(self.settings.get("cpu_threads", 6)),
                    ctx_size=int(self.settings.get("context_size", 2048)),
                    endpoint=str(self.settings.get("local_endpoint")),
                    status_cb=lambda m: self.root.after(0, lambda: self.lbl_status.config(text=m)),
                )
                self.root.after(0, lambda: self.lbl_status.config(text="Model Offline đã sẵn sàng! Nhấn F8 trong game để phân tích."))
            except Exception as exc:
                self.root.after(0, lambda: self.lbl_status.config(text=f"Lỗi nạp model: {exc}"))

        threading.Thread(target=worker, daemon=True).start()

    def _build_analyze_tab(self) -> None:
        # 4 nút chế độ tác vụ gọn
        mode_bar = tk.Frame(self.analyze_frame, bg=C_BG_DEEP)
        mode_bar.pack(fill="x", pady=(0, 6))
        self.task_buttons: dict[str, tk.Button] = {}
        for key, label, _cap in TASK_MODES:
            btn = tk.Button(
                mode_bar,
                text=label,
                command=lambda k=key: self._select_task_mode(k),
                bg=C_BLUE_ACTIVE if key == self.selected_task else C_BG_PANEL,
                fg="#E0F2FE" if key == self.selected_task else C_TEXT_SUB,
                bd=0,
                pady=4,
                font=("Segoe UI", 8, "bold" if key == self.selected_task else "normal"),
                cursor="hand2",
            )
            btn.pack(side="left", fill="x", expand=True, padx=1)
            self.task_buttons[key] = btn

        self.btn_analyze = tk.Button(
            self.analyze_frame,
            text="Phân tích vòng này (F8)",
            command=self.trigger_analyze,
            bg=C_BLUE_BTN,
            fg="#FFFFFF",
            activebackground="#3B82F6",
            activeforeground="#FFFFFF",
            bd=0,
            pady=8,
            font=("Segoe UI", 10, "bold"),
            cursor="hand2",
        )
        self.btn_analyze.pack(fill="x")

        self.lbl_status = tk.Label(
            self.analyze_frame,
            text="Sẵn sàng! Mở TFT PC chế độ Không viền rồi nhấn F8.",
            bg=C_BG_DEEP,
            fg=C_TEXT_SUB,
            font=("Segoe UI", 8),
            anchor="w",
            wraplength=346,
            justify="left",
        )
        self.lbl_status.pack(fill="x", pady=(6, 2))

        self.lbl_metrics = tk.Label(
            self.analyze_frame,
            text="",
            bg=C_BG_INPUT,
            fg=C_SKY_SOFT,
            font=("Consolas", 8),
            anchor="w",
            padx=6,
            pady=3,
        )

        # Vùng kết quả có thanh cuộn
        canvas_wrap = tk.Frame(self.analyze_frame, bg=C_BG_DEEP)
        canvas_wrap.pack(fill="both", expand=True, pady=(4, 0))
        self.result_canvas = tk.Canvas(canvas_wrap, bg=C_BG_DEEP, highlightthickness=0, bd=0)
        scrollbar = tk.Scrollbar(canvas_wrap, orient="vertical", command=self.result_canvas.yview)
        self.result_inner = tk.Frame(self.result_canvas, bg=C_BG_DEEP)
        self.result_inner.bind(
            "<Configure>",
            lambda _e: self.result_canvas.configure(scrollregion=self.result_canvas.bbox("all")),
        )
        self.result_win_id = self.result_canvas.create_window((0, 0), window=self.result_inner, anchor="nw")
        self.result_canvas.bind(
            "<Configure>",
            lambda e: self.result_canvas.itemconfig(self.result_win_id, width=e.width),
        )
        self.result_canvas.configure(yscrollcommand=scrollbar.set)
        self.result_canvas.pack(side="left", fill="both", expand=True)
        scrollbar.pack(side="right", fill="y")

        # Khối <think> thu gọn
        self.think_box = tk.Frame(self.result_inner, bg=C_BG_INPUT, padx=6, pady=5)
        self.btn_think = tk.Button(
            self.think_box,
            text="Hiện suy luận tiếng Việt",
            command=self._toggle_think,
            bg="#0F1C30",
            fg=C_TEXT_SUB,
            bd=0,
            pady=3,
            font=("Segoe UI", 8),
            cursor="hand2",
        )
        self.btn_think.pack(fill="x")
        self.lbl_think = tk.Label(
            self.think_box,
            text="",
            bg=C_BG_INPUT,
            fg="#9CB3CF",
            font=("Consolas", 8),
            justify="left",
            anchor="w",
            wraplength=316,
        )

        # PlanValidator Box
        self.validator_box = tk.Frame(self.result_inner, bg="#081C24", padx=7, pady=6)
        self.lbl_validator = tk.Label(
            self.validator_box,
            text="",
            bg="#081C24",
            fg="#A7F3D0",
            font=("Segoe UI", 8),
            justify="left",
            anchor="w",
            wraplength=316,
        )
        self.lbl_validator.pack(fill="x")
        val_btns = tk.Frame(self.validator_box, bg="#081C24")
        val_btns.pack(fill="x", pady=(4, 0))
        self.btn_val_filtered = tk.Button(
            val_btns,
            text="Áp dụng bản đã lọc",
            command=lambda: self._switch_plan_view(True),
            bg="#0F766E",
            fg="#FFFFFF",
            bd=0,
            pady=3,
            font=("Segoe UI", 8, "bold"),
            cursor="hand2",
        )
        self.btn_val_filtered.pack(side="left", fill="x", expand=True, padx=(0, 3))
        self.btn_val_raw = tk.Button(
            val_btns,
            text="Xem bản gốc từ AI",
            command=lambda: self._switch_plan_view(False),
            bg="#122238",
            fg="#C6D6EA",
            bd=0,
            pady=3,
            font=("Segoe UI", 8),
            cursor="hand2",
        )
        self.btn_val_raw.pack(side="left", fill="x", expand=True, padx=(3, 0))

        # Action Badge + Cards
        self.lbl_action_badge = tk.Label(
            self.result_inner,
            text="HÀNH ĐỘNG: GIỮ TIỀN",
            bg=C_TEAL_BADGE,
            fg=C_TEAL_TEXT,
            font=("Segoe UI", 10, "bold"),
            pady=6,
        )
        self.advice_card = tk.Frame(self.result_inner, bg=C_BG_SUB, padx=8, pady=8)
        self.advice_labels: dict[str, tk.Label] = {}
        for field, color in (
            ("buy", C_TEXT),
            ("sell", "#FECACA"),
            ("in_out", "#E2ECF8"),
            ("carry", C_GOLD_TEXT),
            ("items", "#D8E5F4"),
            ("front", "#D8E5F4"),
        ):
            lbl = tk.Label(
                self.advice_card,
                text="",
                bg=C_BG_SUB,
                fg=color,
                font=("Segoe UI", 9, "bold" if field == "carry" else "normal"),
                justify="left",
                anchor="w",
                wraplength=316,
            )
            lbl.pack(fill="x", pady=2)
            self.advice_labels[field] = lbl

        self.lbl_reason = tk.Label(
            self.result_inner,
            text="",
            bg=C_BG_DEEP,
            fg=C_TEXT_SUB,
            font=("Segoe UI", 8),
            justify="left",
            anchor="w",
            wraplength=324,
        )

        self.btn_ocr_raw = tk.Button(
            self.result_inner,
            text="Xem prompt OCR",
            command=self._toggle_ocr_raw,
            bg="#112036",
            fg=C_TEXT_SUB,
            bd=0,
            padx=8,
            pady=3,
            font=("Segoe UI", 8),
            cursor="hand2",
        )
        self.lbl_ocr_raw = tk.Label(
            self.result_inner,
            text="",
            bg=C_BG_INPUT,
            fg=C_TEXT_SUB,
            font=("Consolas", 8),
            justify="left",
            anchor="w",
            wraplength=316,
            padx=6,
            pady=6,
        )

    def _build_qa_tab(self) -> None:
        tk.Label(
            self.qa_frame,
            text="Hỏi đáp nhanh TFT Set 19 (ghép đồ, tộc hệ, lõi nâng cấp)",
            bg=C_BG_DEEP,
            fg=C_TEXT_SUB,
            font=("Segoe UI", 8),
            anchor="w",
        ).pack(fill="x", pady=(0, 6))

        qrow = tk.Frame(self.qa_frame, bg=C_BG_DEEP)
        qrow.pack(fill="x", pady=(0, 6))
        self.ent_qa = tk.Entry(
            qrow, bg=C_BG_INPUT, fg=C_TEXT, insertbackground=C_TEXT, bd=0, font=("Segoe UI", 9)
        )
        self.ent_qa.pack(side="left", fill="x", expand=True, ipady=5, padx=(0, 6))
        self.ent_qa.bind("<Return>", lambda _e: self.trigger_qa(self.ent_qa.get()))

        self.btn_qa_send = tk.Button(
            qrow,
            text="Hỏi",
            command=lambda: self.trigger_qa(self.ent_qa.get()),
            bg=C_BLUE_BTN,
            fg="#FFFFFF",
            bd=0,
            padx=12,
            pady=5,
            font=("Segoe UI", 9, "bold"),
            cursor="hand2",
        )
        self.btn_qa_send.pack(side="left")

        preset_row = tk.Frame(self.qa_frame, bg=C_BG_DEEP)
        preset_row.pack(fill="x", pady=(0, 8))
        for label, prompt in (
            ("Ghép đồ", "Công thức ghép Vô Cực Kiếm, Cung Xanh và Diệt Khổng Lồ trong TFT Set 19?"),
            ("Tộc hệ", "Gợi ý khung bài 4 tiền mạnh và dễ vào top 4 ở cấp 8 TFT Set 19?"),
            ("Lõi nâng cấp", "Khi nào nên ưu tiên lõi kinh tế và khi nào chọn lõi giao tranh?"),
        ):
            tk.Button(
                preset_row,
                text=label,
                command=lambda p=prompt: self._ask_preset(p),
                bg="#101E34",
                fg="#CFDDF0",
                bd=0,
                pady=4,
                font=("Segoe UI", 8),
                cursor="hand2",
            ).pack(side="left", fill="x", expand=True, padx=2)

        self.lbl_qa_metrics = tk.Label(
            self.qa_frame, text="", bg=C_BG_DEEP, fg=C_SKY_SOFT, font=("Consolas", 8), anchor="w"
        )
        self.lbl_qa_metrics.pack(fill="x")

        self.txt_qa_answer = tk.Text(
            self.qa_frame,
            bg=C_BG_SUB,
            fg="#DCE7F5",
            bd=0,
            wrap="word",
            font=("Segoe UI", 9),
            padx=8,
            pady=8,
            height=18,
        )
        self.txt_qa_answer.insert("1.0", "Nhập câu hỏi hoặc bấm 1 nút gợi ý ở trên để hỏi nhanh chuyên gia TFT Set 19.")
        self.txt_qa_answer.configure(state="disabled")
        self.txt_qa_answer.pack(fill="both", expand=True, pady=(4, 0))

    def _select_task_mode(self, key: str) -> None:
        self.selected_task = key
        for k, btn in self.task_buttons.items():
            active = k == key
            btn.configure(
                bg=C_BLUE_ACTIVE if active else C_BG_PANEL,
                fg="#E0F2FE" if active else C_TEXT_SUB,
                font=("Segoe UI", 8, "bold" if active else "normal"),
            )

    def switch_tab(self, open_qa: bool) -> None:
        self.is_qa_tab = open_qa
        if open_qa:
            self.analyze_frame.pack_forget()
            self.qa_frame.pack(fill="both", expand=True)
        else:
            self.qa_frame.pack_forget()
            self.analyze_frame.pack(fill="both", expand=True)
        self.btn_tab_analyze.configure(
            bg="#172D4C" if not open_qa else C_BG_INPUT,
            fg=C_TEXT if not open_qa else C_TEXT_SUB,
        )
        self.btn_tab_qa.configure(
            bg="#172D4C" if open_qa else C_BG_INPUT,
            fg=C_TEXT if open_qa else C_TEXT_SUB,
        )

    def toggle_settings(self) -> None:
        self.is_settings_open = not self.is_settings_open
        if self.is_settings_open:
            self.settings_frame.pack(fill="x", pady=(0, 8), before=self.qa_frame if self.is_qa_tab else self.analyze_frame)
        else:
            self.settings_frame.pack_forget()

    def set_expanded(self, expand: bool) -> None:
        self.is_expanded = expand
        if expand:
            self.bubble_win.withdraw()
            self.root.deiconify()
            self.root.attributes("-topmost", True)
        else:
            self.root.withdraw()
            self.bubble_win.deiconify()
            self.bubble_win.attributes("-topmost", True)

    def _toggle_think(self) -> None:
        self.is_thinking_open = not self.is_thinking_open
        self._render_thinking()

    def _toggle_ocr_raw(self) -> None:
        self.is_ocr_open = not self.is_ocr_open
        if self.is_ocr_open:
            self.lbl_ocr_raw.pack(fill="x", pady=(4, 6))
            self.btn_ocr_raw.configure(text="Ẩn prompt OCR")
        else:
            self.lbl_ocr_raw.pack_forget()
            self.btn_ocr_raw.configure(text="Xem prompt OCR")

    def _switch_plan_view(self, filtered: bool) -> None:
        self.showing_filtered = filtered
        if self.latest_validated is not None:
            self._render_validated(self.latest_validated)

    def _poll_hotkeys(self) -> None:
        try:
            while True:
                evt = self.hotkey_queue.get_nowait()
                if evt == "analyze":
                    if not self.is_expanded:
                        self.set_expanded(True)
                    if self.is_qa_tab:
                        self.switch_tab(False)
                    self.trigger_analyze()
                elif evt == "toggle_collapse":
                    self.set_expanded(not self.is_expanded)
        except queue.Empty:
            pass
        self.root.after(120, self._poll_hotkeys)

    def trigger_analyze(self) -> None:
        if self.is_busy:
            return
        self.is_busy = True
        self.btn_analyze.configure(state="disabled", text="Đang chụp OCR & phân tích...")
        self.bubble_badge.configure(text="OCR", bg=C_BLUE_BTN, fg="#FFFFFF")
        self.lbl_status.configure(text="Đang chụp 4 vùng màn hình TFT PC và chạy RapidOCR song song...")

        task_mode = self.selected_task
        settings_copy = dict(self.settings)

        def worker() -> None:
            try:
                # Tạm ẩn cửa sổ overlay trong 60ms để không che bàn cờ TFT khi chụp
                self.root.after(0, lambda: self.root.attributes("-alpha", 0.0))
                time.sleep(0.08)
                ocr_state = self.ocr_engine.capture_and_ocr(str(settings_copy.get("locked_units", "")))
                self.root.after(0, lambda: self.root.attributes("-alpha", 0.96))

                self.root.after(
                    0,
                    lambda: (
                        self.lbl_ocr_raw.configure(text=ocr_state["combined_prompt"]),
                        self.bubble_badge.configure(text="AI", bg=C_BLUE_BTN, fg="#FFFFFF"),
                        self.lbl_status.configure(
                            text=f"OCR xong ({ocr_state['ocr_ms']}ms). Đang gọi AI suy luận tiếng Việt..."
                        ),
                    ),
                )

                res = self.ai_client.analyze_round(
                    ocr_state,
                    settings_copy,
                    task_mode,
                    status_cb=lambda m: self.root.after(0, lambda: self.lbl_status.configure(text=m)),
                )
                self.root.after(0, lambda: self._on_analyze_success(ocr_state, res))
            except Exception as exc:
                self.root.after(0, lambda: self.root.attributes("-alpha", 0.96))
                self.root.after(0, lambda: self._on_analyze_error(str(exc)))

        threading.Thread(target=worker, daemon=True).start()

    def _on_analyze_success(self, ocr_state: dict[str, Any], res: dict[str, Any]) -> None:
        self.is_busy = False
        self.btn_analyze.configure(state="normal", text="Phân tích vòng này (F8)")
        self.bubble_badge.configure(text="ĐTCL", bg=C_BG_DEEP, fg=C_SKY_SOFT)

        total_ms = res["ocr_ms"] + res["ai_ms"]
        tok_part = f" • {res['tok_s']:.1f} tok/s" if res["tok_s"] > 0 else ""
        self.lbl_metrics.configure(
            text=f"Phản hồi: {total_ms / 1000:.2f}s (OCR {res['ocr_ms']}ms + AI {res['ai_ms']}ms){tok_part} • max={res['max_tokens']}"
        )
        self.lbl_metrics.pack(fill="x", pady=(2, 4), before=self.result_canvas.master)

        validated = res["validated"]
        warn_count = len(validated["warnings"])
        guard_str = f"Đã lọc {warn_count} cảnh báo" if warn_count else "PlanValidator OK"
        self.lbl_status.configure(
            text=f"Vòng {ocr_state['stage']} | HP {ocr_state['hp']} | Vàng {ocr_state['gold']} • {guard_str}"
        )

        self.latest_thinking = res.get("thinking")
        self.is_thinking_open = bool(self.settings.get("show_thinking", False))
        self.latest_validated = validated
        self.showing_filtered = True

        self._render_thinking()
        self._render_validated(validated)

    def _on_analyze_error(self, msg: str) -> None:
        self.is_busy = False
        self.btn_analyze.configure(state="normal", text="Phân tích vòng này (F8)")
        self.bubble_badge.configure(text="!", bg=C_RED_ACCENT, fg="#FFFFFF")
        self.lbl_status.configure(text=f"Lỗi: {msg}")

    def _render_thinking(self) -> None:
        if not self.latest_thinking:
            self.think_box.pack_forget()
            return
        self.think_box.pack(fill="x", pady=(0, 6))
        self.lbl_think.configure(text=self.latest_thinking)
        if self.is_thinking_open:
            self.lbl_think.pack(fill="x", pady=(4, 0))
            self.btn_think.configure(text="Thu gọn suy luận tiếng Việt")
        else:
            self.lbl_think.pack_forget()
            self.btn_think.configure(text="Hiện suy luận tiếng Việt")

    def _render_validated(self, validated: dict[str, Any]) -> None:
        warnings = validated["warnings"]
        if warnings:
            self.validator_box.pack(fill="x", pady=(0, 6))
            bg = "#081C24" if self.showing_filtered else "#2C0E17"
            fg = "#A7F3D0" if self.showing_filtered else "#FECACA"
            header = (
                f"Đã tự lọc sạch {len(warnings)} lỗi AI:"
                if self.showing_filtered
                else f"Bản gốc AI có {len(warnings)} lỗi chưa lọc:"
            )
            self.validator_box.configure(bg=bg)
            self.lbl_validator.configure(
                bg=bg, fg=fg, text=header + "\n" + "\n".join(f"• {w}" for w in warnings)
            )
            self.btn_val_filtered.configure(
                bg="#0F766E" if self.showing_filtered else "#122238",
                fg="#FFFFFF" if self.showing_filtered else "#C6D6EA",
            )
            self.btn_val_raw.configure(
                bg=C_RED_ACCENT if not self.showing_filtered else "#122238",
                fg="#FFFFFF" if not self.showing_filtered else "#C6D6EA",
            )
        else:
            self.validator_box.pack_forget()

        adv = validated["filtered"] if self.showing_filtered else validated["original"]
        action = adv["action"]
        headline = adv.get("compact_headline") or f"HÀNH ĐỘNG: {format_action_vn(action)}"
        if action == "ROLL":
            self.lbl_action_badge.configure(text=headline, bg=C_RED_BADGE, fg=C_RED_TEXT)
        elif action == "LEVEL":
            self.lbl_action_badge.configure(text=headline, bg=C_LEVEL_BADGE, fg=C_LEVEL_TEXT)
        else:
            self.lbl_action_badge.configure(text=headline, bg=C_TEAL_BADGE, fg=C_TEAL_TEXT)
        self.lbl_action_badge.pack(fill="x", pady=(0, 6))

        self.advice_card.pack(fill="x", pady=(0, 6))
        self.advice_labels["buy"].configure(
            text="Mua: " + (", ".join(adv["buy"]) if adv["buy"] else "Không cần mua thêm")
        )
        self.advice_labels["sell"].configure(
            text="Bán: " + (", ".join(adv["sell"]) if adv["sell"] else "Giữ nguyên hàng chờ")
        )
        self.advice_labels["in_out"].configure(text=f"Vào / Ra: {adv['in_out']}")
        self.advice_labels["carry"].configure(text=f"Chủ lực / Lựa chọn: {adv['carry']}")
        self.advice_labels["items"].configure(
            text="Ghép đồ: " + (" • ".join(adv["items"]) if adv["items"] else "Chờ mảnh phù hợp")
        )
        self.advice_labels["front"].configure(
            text="Dàn chắn: " + (", ".join(adv["front"]) if adv["front"] else "Giữ tuyến trước hiện tại")
        )

        self.lbl_reason.configure(text=adv["reason"])
        self.lbl_reason.pack(fill="x", pady=(0, 6))
        self.btn_ocr_raw.pack(anchor="w", pady=(0, 4))

    def _ask_preset(self, prompt: str) -> None:
        self.ent_qa.delete(0, tk.END)
        self.ent_qa.insert(0, prompt)
        self.trigger_qa(prompt)

    def trigger_qa(self, question: str) -> None:
        clean_q = question.strip()
        if not clean_q or self.is_busy:
            return
        self.is_busy = True
        self.btn_qa_send.configure(state="disabled")
        self._set_qa_text("Đang hỏi chuyên gia TFT Set 19 (100% Offline)...")
        settings_copy = dict(self.settings)

        def worker() -> None:
            try:
                res = self.ai_client.ask_question(
                    clean_q,
                    settings_copy,
                    status_cb=lambda m: self.root.after(0, lambda: self._set_qa_text(m)),
                )
                tok_str = f" • {res['tok_s']:.1f} tok/s" if res["tok_s"] > 0 else ""
                self.root.after(
                    0,
                    lambda: (
                        self.lbl_qa_metrics.configure(text=f"Phản hồi: {res['ai_ms'] / 1000:.2f}s{tok_str}"),
                        self._set_qa_text(res["answer"]),
                        self.btn_qa_send.configure(state="normal"),
                    ),
                )
            except Exception as exc:
                self.root.after(
                    0,
                    lambda: (
                        self._set_qa_text(f"Lỗi hỏi đáp: {exc}"),
                        self.btn_qa_send.configure(state="normal"),
                    ),
                )
            finally:
                self.is_busy = False

        threading.Thread(target=worker, daemon=True).start()

    def _set_qa_text(self, text: str) -> None:
        self.txt_qa_answer.configure(state="normal")
        self.txt_qa_answer.delete("1.0", tk.END)
        self.txt_qa_answer.insert("1.0", text)
        self.txt_qa_answer.configure(state="disabled")

    def quit_app(self) -> None:
        self.hotkey_thread.stop()
        self.server_mgr.stop()
        try:
            self.root.destroy()
        except Exception:
            pass

    def run(self) -> None:
        self.root.mainloop()


def main() -> None:
    try:
        app = TftPcOverlayApp()
        app.run()
    except Exception as exc:
        try:
            messagebox.showerror("TFT Overlay PC", f"Lỗi khởi chạy ứng dụng:\n{exc}")
        except Exception:
            print(f"[ERROR] {exc}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
