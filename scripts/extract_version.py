import re
import sys
from pathlib import Path

def extract_version(file_path):
    try:
        with open(file_path, 'r', encoding='utf-8') as f:
            content = f.read()

        if 'public static final String VERSION = ModVersion.VERSION;' in content:
            content = Path(file_path).with_name('ModVersion.java').read_text(encoding='utf-8')

        # Prefer the compile-time VERSION constant used by narrow injection
        # payloads. Keep the old literal-return form as a compatibility fallback.
        pattern = r'public\s+static\s+final\s+String\s+VERSION\s*=\s*"([^"]+)"\s*;'
        match = re.search(pattern, content)

        if match:
            return match.group(1)

        pattern = r'public\s+static\s+String\s+version\(\)\s*\{\s*return\s*"([^"]+)";'
        match = re.search(pattern, content)

        if match:
            return match.group(1)
        else:
            return "找不到版本號"

    except FileNotFoundError:
        return "檔案不存在"

# 執行範例
if __name__ == "__main__":
    # 若透過終端機執行：python script.py 路徑/ModGame.java
    target_file = sys.argv[1] if len(sys.argv) > 1 else "ModGame.java"
    print(extract_version(target_file))
