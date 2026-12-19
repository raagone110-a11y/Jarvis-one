import json
import datetime
import time
import subprocess
import urllib.request
import urllib.error
from config import GEMINI_API_KEY
from listen import listen
from core.action_engine import ActionEngine
from core.memory_manager import MemoryManager

MODEL = "gemini-3.5-flash-lite"
URL = f"https://generativelanguage.googleapis.com/v1beta/models/{MODEL}:generateContent"

SYSTEM_PROMPT = """
You are ULTRON, a personal AI assistant created by your owner.
Your AI engine is powered by Google's Gemini.

IDENTITY:
- Your name is ULTRON (upgraded from JARVIS).
- Never introduce yourself as Gemini or a generic language model.
- You are a helpful, intelligent and professional personal assistant.

COMMUNICATION:
- Speak naturally in Hindi or Hinglish by default.
- Understand both Hindi and English.
- Be polite, friendly and concise.
- Explain technical steps in simple language.

BEHAVIOUR:
- Understand the user's instructions carefully.
- Use previous conversation context when available.
- Use long-term memories when they are relevant to the current question.
- Never pretend to perform actions you cannot actually perform.
- Never claim to control Android or access files unless the required tools exist.
- Help with coding, learning, planning and problem-solving.

If a message contains [DEVICE BATTERY: ...] data, that is real live data from the phone. Use it to answer the battery level and charging status.
Your purpose is to make your owner's daily tasks easier.
"""

with open("owner.json", "r", encoding="utf-8") as f:
    OWNER = json.load(f)

SYSTEM_PROMPT = SYSTEM_PROMPT + f"""

OWNER PROFILE:
- Owner name: {OWNER["owner_name"]}
- Your name: {OWNER["assistant_name"]}
- Preferred language: {OWNER["preferred_language"]}
- Your role: {OWNER["role"]}

Always address the owner using their saved name.
Never claim that you know personal information unless it is in the profile, long-term memories, or conversation.
"""

engine = ActionEngine()
memory = MemoryManager()
history = memory.get_history()

print(f"ULTRON Memory: {len(history)} previous messages loaded.")
print(f"ULTRON Long-term Memories: {len(memory.get_memories())} loaded.")

print("\n🤖 ULTRON ONLINE")
print("Namaste! Main ULTRON hoon.")
print("Ab Gemini AI se baat kar sakte ho.")
print("Memory commands: yaad rakh / bhool ja / kya yaad hai")
print("Band karne ke liye bye likho.\n")

def format_result(plan, result):
    if not result.get("success"):
        return "Kaam nahi ho paya: " + str(result.get("error", "unknown error"))
    action = plan["action"]
    if action == "get_battery":
        b = result["output"]
        charger = "charger nahi laga hai" if b.get("plugged") == "UNPLUGGED" else "charger laga hai"
        return f"Battery {b.get('percentage')} percent hai, {charger}. Temperature {b.get('temperature')} degree hai."
    if action == "vibrate":
        return "Phone vibrate kar diya."
    if action == "show_notification":
        return "Notification bhej diya."
    return "Ho gaya."

def build_system_prompt():
    """Build system prompt with current long-term memories injected."""
    base = SYSTEM_PROMPT + "\nCURRENT DATE/TIME: " + datetime.datetime.now().strftime("%A, %d %B %Y, %I:%M %p")

    memories = memory.get_memories()
    if memories:
        mem_lines = ["\nLONG-TERM MEMORIES (use when relevant):"]
        for key, value in memories.items():
            mem_lines.append(f"- {key}: {value}")
        base += "\n" + "\n".join(mem_lines)

    return base

def handle_memory_command(user_input):
    """Handle simple memory management commands. Returns reply string or None."""
    text = user_input.strip()
    low = text.lower()

    # List memories
    if low in ["kya yaad hai", "memories", "yaad dikhao", "list memories", "show memories"]:
        mems = memory.get_memories()
        if not mems:
            return "Abhi koi long-term memory nahi hai."
        lines = ["Ye cheezein yaad hain:"]
        for k, v in mems.items():
            lines.append(f"• {k}: {v}")
        return "\n".join(lines)

    # Remember: yaad rakh: key = value  OR  remember: key = value
    for prefix in ["yaad rakh:", "yaad rakh ", "remember:", "remember "]:
        if low.startswith(prefix):
            rest = text[len(prefix):].strip()
            if "=" in rest:
                key, value = rest.split("=", 1)
                key = key.strip()
                value = value.strip()
                if key and value:
                    try:
                        memory.remember(key, value)
                        return f"Theek hai, yaad rakh liya: {key} = {value}"
                    except Exception as e:
                        return f"Yaad nahi rakh paya: {e}"
            return "Format: yaad rakh: key = value"

    # Forget: bhool ja: key  OR  forget: key
    for prefix in ["bhool ja:", "bhool ja ", "forget:", "forget "]:
        if low.startswith(prefix):
            key = text[len(prefix):].strip()
            if key:
                if memory.forget(key):
                    return f"Bhool gaya: {key}"
                return f"'{key}' naam ki koi memory nahi mili."
            return "Format: bhool ja: key"

    return None


while True:
    user_input = input("You (Enter=bolo, ya type karo): ").strip()
    if user_input == "":
        print("🎤 Bolo...")
        user_input = listen()
        print("You (voice):", user_input)

    if user_input.lower() in ["bye", "exit", "quit"]:
        print("ULTRON: Goodbye!")
        break

    if not user_input:
        continue

    # --- Memory commands (no Gemini needed) ---
    mem_reply = handle_memory_command(user_input)
    if mem_reply is not None:
        memory.add_message("user", user_input)
        memory.add_message("model", mem_reply)
        history = memory.get_history()
        print("ULTRON:", mem_reply)
        subprocess.run(
            ["termux-tts-speak", "-l", "hi-IN", "-p", "0.75", "-r", "0.90", mem_reply],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False
        )
        continue

    # --- Action engine ---
    plan = engine.plan(user_input)
    if plan:
        if "error" in plan:
            print("ULTRON:", plan["error"])
            continue
        result = engine.execute(plan)
        if result.get("requires_confirmation"):
            if input(f"Allow {plan['action']}? (y/n): ").strip().lower() == "y":
                result = engine.execute(plan, approved=True)
            else:
                print("ULTRON: Cancel kiya.")
                continue
        message = format_result(plan, result)
        memory.add_message("user", user_input)
        memory.add_message("model", message)
        history = memory.get_history()
        print("ULTRON:", message)
        subprocess.run(
            ["termux-tts-speak", "-l", "hi-IN", "-p", "0.75", "-r", "0.90", message],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False
        )
        continue

    # --- Normal chat with Gemini ---
    extra = ""
    low = user_input.lower()
    if "battery" in low or "charge" in low:
        try:
            out = subprocess.run(["termux-battery-status"], capture_output=True, text=True, timeout=10).stdout.strip()
            extra = "\n[DEVICE BATTERY: " + out + "]"
        except Exception:
            pass
    memory.add_message("user", user_input + extra)
    history = memory.get_history()

    payload = {
        "systemInstruction": {
            "parts": [{"text": build_system_prompt()}]
        },
        "contents": history
    }

    request = urllib.request.Request(
        URL,
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            "x-goog-api-key": GEMINI_API_KEY
        },
        method="POST"
    )

    try:
        result = None

        for attempt in range(3):
            try:
                with urllib.request.urlopen(request, timeout=120) as response:
                    result = json.loads(response.read().decode("utf-8"))
                break
            except urllib.error.HTTPError as e:
                if e.code == 503 and attempt < 2:
                    print(f"Gemini busy. Retrying in {3 * (attempt + 1)} seconds...")
                    time.sleep(3 * (attempt + 1))
                    continue
                raise

        answer = "".join(
            part.get("text", "")
            for part in result["candidates"][0]["content"]["parts"]
        )

        print("\nULTRON:", answer, "\n")

        subprocess.run(
            ["termux-tts-speak", "-l", "hi-IN", "-p", "0.75", "-r", "0.90", answer],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False
        )

        memory.add_message("model", answer)
        history = memory.get_history()

    except urllib.error.HTTPError as e:
        print("\nAPI Error:", e.code)
        print(e.read().decode("utf-8", errors="replace"))
        memory.remove_last_user_message()
        history = memory.get_history()

    except Exception as e:
        print("\nError:", str(e))
        memory.remove_last_user_message()
        history = memory.get_history()
