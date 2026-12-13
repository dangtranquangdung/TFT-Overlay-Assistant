#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Huấn luyện (Fine-tune LoRA) 100 bước cho Qwen3-0.6B chuẩn 34306/LLM_TFT
Mục tiêu:
  1) Ép 100% khối suy luận <think>...</think> và trường reason bằng tiếng Việt có dấu.
  2) Tối ưu định dạng đầu vào gọn nhẹ tiết kiệm ~35-42% token mỗi vòng.
  3) Xuất trực tiếp file tft-qwen3-0.6b-vn-q8_0.gguf để nạp vào app Android.

Cách chạy trên Google Colab (T4 GPU miễn phí) hoặc máy có GPU NVIDIA:
    pip install "unsloth[colab-new]" datasets trl transformers accelerate
    python scripts/train_tft_vn_100.py --steps 100 --export-gguf

Chữ ký: tele:@ShinFein888
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

AUTHOR_SIGNATURE = "tele:@ShinFein888"

SYSTEM_PROMPT_VN = (
    "Bạn là huấn luyện viên TFT Set 19 cấp Thách Đấu, điều khiển tool tự chơi. "
    "Đọc trạng thái và chỉ trả lời đúng một object JSON theo yêu cầu. "
    "Mọi suy luận bên trong <think>...</think> và trường reason PHẢI viết 100% bằng tiếng Việt có dấu."
)

ARCHETYPES = [
    ("Scrap Pháo Thủ", "Corki", "Ezreal", ["Illaoi", "Garen", "Swain", "Ekko"], ["Infinity Edge", "Last Whisper", "Red Buff"]),
    ("Học Viện Tiên Tri", "Heimerdinger", "Lux", ["Illaoi", "Blitzcrank", "Rell", "Leona"], ["Blue Buff", "Archangel's Staff", "Nashor Tooth"]),
    ("Chinh Phục Đấu Sĩ", "Ambessa", "Darius", ["Swain", "Garen", "Mordekaiser", "Vi"], ["Bloodthirster", "Titan's Resolve", "Sterak's Gage"]),
    ("Nổi Loạn Xạ Thủ", "Zoe", "Vex", ["Illaoi", "Irelia", "Sett", "Akali"], ["Spear of Shojin", "Jeweled Gauntlet", "Giant Slayer"]),
    ("Cảnh Binh Song Đấu", "Vi", "Camille", ["Loris", "Vi", "Steb", "Garen"], ["Bloodthirster", "Sterak's Gage", "Edge of Night"]),
]

STAGES = ["2-1", "2-5", "3-2", "3-5", "4-1", "4-2", "4-5", "5-1", "5-2", "6-1"]


def build_100_vietnamese_samples(output_jsonl: Path) -> list[dict]:
    samples: list[dict] = []
    for idx in range(100):
        name, carry, holder, front, items = ARCHETYPES[idx % len(ARCHETYPES)]
        stage = STAGES[idx % len(STAGES)]
        major = int(stage.split("-")[0])
        hp = max(18, min(98, 96 - major * 11 + ((idx * 7) % 23) - 10))
        gold = 18 + ((idx * 13) % 44)
        level = min(9, max(4, major + 2 + (1 if idx % 2 == 0 else 0)))

        if hp <= 48 and gold >= 24 and major >= 4:
            action = "ROLL"
            think = (
                f"Phân tích vòng {stage}: máu còn thấp ({hp} máu), có {gold} vàng ở cấp {level}. "
                f"Bắt buộc xoay cửa hàng nâng {carry} 2 sao và {front[0]} để cầm máu ngay."
            )
            reason = f"Máu thấp ở vòng {stage}, xoay cửa hàng chốt khung {name} 2 sao."
        elif stage in ("3-2", "4-1", "4-2") and gold >= 34 and level < 8 and hp >= 55:
            action = "LEVEL"
            think = (
                f"Phân tích vòng {stage}: máu khỏe ({hp} máu) cùng {gold} vàng ở cấp {level}. "
                f"Bấm lên cấp bổ sung {front[3]} để giữ chuỗi thắng và bảo toàn lợi tức."
            )
            reason = f"Lên cấp ở vòng {stage} để thêm {front[3]} và duy trì chuỗi thắng."
        else:
            action = "SAVE"
            think = (
                f"Phân tích vòng {stage}: đang có {hp} máu và {gold} vàng ở cấp {level}. "
                f"Đội hình tạm ổn định, ưu tiên giữ tiền tích mốc lợi tức cho nhịp lên cấp sau."
            )
            reason = f"Giữ tiền tích lợi tức ở vòng {stage}, chuẩn bị nâng cấp đội hình {name}."

        user_prompt = (
            f"Vòng:{stage}|Máu:{hp}|Vàng:{gold}|Cấp:{level}\n"
            f"Sân:{front[0]} 2*, {front[1]} 1*, {holder} 2*[{items[0]}], {carry} 1*[{items[2]}]\n"
            f"Chờ:{carry} 1*, {front[0]} 1*\n"
            f"Cửa hàng:{carry}, {front[0]}, {front[3]}, Ziggs, Nami\n"
            f"Đồ:B.F. Sword, Sparring Gloves, Chain Vest|Khóa:{carry}"
        )

        payload = {
            "action": action,
            "buy": [carry, front[0], front[3]],
            "sell": [],
            "in_out": f"Vào: {front[3]} | Ra: Giữ nguyên",
            "carry": f"{carry} 2*",
            "items": [f"{items[0]} + {items[1]} -> {carry}"],
            "front": front[:3],
            "reason": reason,
        }

        assistant_text = f"<think>\n{think}\n</think>\n{json.dumps(payload, ensure_ascii=False)}"
        samples.append(
            {
                "messages": [
                    {"role": "system", "content": SYSTEM_PROMPT_VN},
                    {"role": "user", "content": user_prompt},
                    {"role": "assistant", "content": assistant_text},
                ]
            }
        )

    output_jsonl.parent.mkdir(parents=True, exist_ok=True)
    with output_jsonl.open("w", encoding="utf-8") as f:
        for row in samples:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")
    return samples


def run_lora_training(dataset_path: Path, max_steps: int, export_gguf: bool) -> None:
    try:
        from datasets import load_dataset
        from trl import SFTConfig, SFTTrainer
        from unsloth import FastLanguageModel
    except ImportError:
        print("[THÔNG BÁO] Chưa cài unsloth/trl/datasets trên máy hiện tại.")
        print(f"[OK] Đã tạo sẵn bộ dữ liệu 100 mẫu tiếng Việt tại: {dataset_path}")
        print("Hãy chạy script này trên Google Colab (T4 GPU) để huấn luyện LoRA và xuất file .gguf.")
        return

    model, tokenizer = FastLanguageModel.from_pretrained(
        model_name="Qwen/Qwen3-0.6B",
        max_seq_length=1024,
        load_in_4bit=True,
    )
    model = FastLanguageModel.get_peft_model(
        model,
        r=16,
        target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"],
        lora_alpha=32,
        lora_dropout=0.0,
        bias="none",
        use_gradient_checkpointing="unsloth",
    )

    dataset = load_dataset("json", data_files=str(dataset_path), split="train")

    def format_chat(batch):
        texts = [
            tokenizer.apply_chat_template(msgs, tokenize=False, add_generation_prompt=False)
            for msgs in batch["messages"]
        ]
        return {"text": texts}

    dataset = dataset.map(format_chat, batched=True)

    trainer = SFTTrainer(
        model=model,
        tokenizer=tokenizer,
        train_dataset=dataset,
        dataset_text_field="text",
        args=SFTConfig(
            output_dir="outputs/tft_vn_100",
            max_steps=max_steps,
            per_device_train_batch_size=2,
            gradient_accumulation_steps=4,
            learning_rate=2e-4,
            logging_steps=10,
            warmup_steps=10,
            optim="adamw_8bit",
            seed=3407,
        ),
    )
    trainer.train()

    if export_gguf:
        model.save_pretrained_gguf(
            "outputs/tft_qwen3_0.6b_vn_gguf",
            tokenizer,
            quantization_method="q8_0",
        )
        print("[HOÀN TẤT] Đã xuất file .gguf (q8_0) 100% tiếng Việt tại outputs/tft_qwen3_0.6b_vn_gguf/")


def main() -> None:
    parser = argparse.ArgumentParser(description="Huấn luyện 100 bước Qwen3-0.6B 100% tiếng Việt")
    parser.add_argument("--steps", type=int, default=100, help="Số bước huấn luyện (mặc định 100)")
    parser.add_argument("--dataset", type=str, default="data/tft_set19_vn_think_100.jsonl")
    parser.add_argument("--export-gguf", action="store_true", help="Tự động xuất file .gguf q8_0")
    args = parser.parse_args()

    dataset_path = Path(args.dataset)
    build_100_vietnamese_samples(dataset_path)
    print(f"[{AUTHOR_SIGNATURE}] Đã chuẩn bị 100 mẫu huấn luyện <think> tiếng Việt tại {dataset_path}")
    run_lora_training(dataset_path, args.steps, args.export_gguf)


if __name__ == "__main__":
    main()
