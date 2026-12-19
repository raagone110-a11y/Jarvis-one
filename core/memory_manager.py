import json
import os
import tempfile
from datetime import datetime, timezone
from pathlib import Path


class MemoryManager:
    def __init__(
        self,
        history_file="jarvis_memory.json",
        long_term_file="jarvis_long_term_memory.json",
        max_messages=30
    ):
        self.history_file = Path(history_file)
        self.long_term_file = Path(long_term_file)
        self.max_messages = max_messages

        self.history = self._load_history()
        self.memories = self._load_long_term()

    def _atomic_save(self, path, data):
        path.parent.mkdir(parents=True, exist_ok=True)
        fd, temp_path = tempfile.mkstemp(
            prefix=path.name + ".",
            suffix=".tmp",
            dir=str(path.parent)
        )
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as file:
                json.dump(data, file, ensure_ascii=False, indent=2)
                file.flush()
                os.fsync(file.fileno())
            os.replace(temp_path, path)
        except Exception:
            try:
                os.unlink(temp_path)
            except OSError:
                pass
            raise

    def _load_history(self):
        try:
            with self.history_file.open("r", encoding="utf-8") as file:
                data = json.load(file)

            if not isinstance(data, list):
                return []

            return [
                item for item in data
                if isinstance(item, dict)
                and item.get("role") in ("user", "model")
                and isinstance(item.get("parts"), list)
            ][-self.max_messages:]

        except (FileNotFoundError, json.JSONDecodeError, OSError):
            return []

    def _load_long_term(self):
        try:
            with self.long_term_file.open("r", encoding="utf-8") as file:
                data = json.load(file)

            if (
                isinstance(data, dict)
                and data.get("version") == 1
                and isinstance(data.get("memories"), dict)
            ):
                return data["memories"]

        except (FileNotFoundError, json.JSONDecodeError, OSError):
            pass

        return {}

    def get_history(self):
        return self.history.copy()

    def add_message(self, role, text):
        if role not in ("user", "model"):
            raise ValueError("Invalid message role")

        if not isinstance(text, str):
            raise TypeError("Message must be text")

        self.history.append({
            "role": role,
            "parts": [{"text": text}]
        })

        self.history = self.history[-self.max_messages:]
        self._atomic_save(self.history_file, self.history)

    def get_memories(self):
        return {
            key: item["value"]
            for key, item in self.memories.items()
            if isinstance(item, dict) and "value" in item
        }

    def remember(self, key, value):
        if not isinstance(key, str) or not key.strip():
            raise ValueError("Memory key cannot be empty")

        if not isinstance(value, str) or not value.strip():
            raise ValueError("Memory value cannot be empty")

        key = key.strip()[:100]
        value = value.strip()[:2000]

        self.memories[key] = {
            "value": value,
            "updated_at": datetime.now(timezone.utc).isoformat()
        }

        self._save_long_term()

    def forget(self, key):
        if key in self.memories:
            del self.memories[key]
            self._save_long_term()
            return True
        return False

    def remove_last_user_message(self):
        """Remove the last user message (used for API error rollback)."""
        if self.history and self.history[-1].get("role") == "user":
            self.history.pop()
            self._atomic_save(self.history_file, self.history)
            return True
        return False

    def _save_long_term(self):
        self._atomic_save(
            self.long_term_file,
            {
                "version": 1,
                "memories": self.memories
            }
        )
