"""LabGuard 统一配置管理（支持环境变量与命令行覆盖，杜绝明文凭据硬编码）。"""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_DATA_DIR = PROJECT_ROOT / "runtime_data"
DEFAULT_DATASETS_DIR = PROJECT_ROOT / "datasets"


@dataclass(frozen=True)
class MqttConfig:
    host: str = "127.0.0.1"
    port: int = 1883
    username: str = ""
    password: str = ""
    keepalive: int = 30
    timeout: float = 5.0

    @classmethod
    def from_env(cls) -> "MqttConfig":
        return cls(
            host=os.getenv("LABGUARD_MQTT_HOST", "127.0.0.1"),
            port=int(os.getenv("LABGUARD_MQTT_PORT", "1883")),
            username=os.getenv("LABGUARD_MQTT_USER", ""),
            password=os.getenv("LABGUARD_MQTT_PASS", ""),
            keepalive=int(os.getenv("LABGUARD_MQTT_KEEPALIVE", "30")),
            timeout=float(os.getenv("LABGUARD_MQTT_TIMEOUT", "5.0")),
        )


@dataclass(frozen=True)
class GateConfig:
    """边缘不确定性门控与帕累托前沿可调配置（对应 Skill: lab-env-assess）。"""

    escalate_cost: float = 0.25
    cost_wrong_act: float = 1.00
    debounce_steps: int = 3
    cooldown_seconds: float = 30.0
    baseline_alpha: float = 0.02  # 正常工况下动态基线缓慢跟踪系数（适应季节/昼夜变化）
    window_size: int = 6          # 滑窗长度（每步约 5 秒，共 30 秒趋势窗口）

    @classmethod
    def from_env(cls) -> "GateConfig":
        return cls(
            escalate_cost=float(os.getenv("LABGUARD_ESCALATE_COST", "0.25")),
            cost_wrong_act=float(os.getenv("LABGUARD_COST_WRONG_ACT", "1.00")),
            debounce_steps=int(os.getenv("LABGUARD_DEBOUNCE_STEPS", "3")),
            cooldown_seconds=float(os.getenv("LABGUARD_COOLDOWN_SEC", "30.0")),
        )


@dataclass(frozen=True)
class LlmConfig:
    """可选外部大语言模型规划器配置（兼容 OpenAI / 华为云 ModelArts / DeepSeek API）。"""

    api_url: str = ""
    api_key: str = ""
    model: str = ""
    timeout: float = 15.0

    @property
    def enabled(self) -> bool:
        return bool(self.api_url and self.api_key and self.model)

    @classmethod
    def from_env(cls) -> "LlmConfig":
        return cls(
            api_url=os.getenv("LABGUARD_LLM_URL", ""),
            api_key=os.getenv("LABGUARD_LLM_KEY", ""),
            model=os.getenv("LABGUARD_LLM_MODEL", ""),
            timeout=float(os.getenv("LABGUARD_LLM_TIMEOUT", "15.0")),
        )
