from io import BytesIO
import re
import sys
from urllib.request import urlopen
import xml.etree.ElementTree as ET
from zipfile import ZipFile

from spd_source import detect_game_package
from _inject_app_name import smm_app_name


PLAY_GAMES_MAVEN = (
    'https://dl.google.com/dl/android/maven2/'
    'com/google/android/gms/play-services-games-v2'
)

def patch_gradle(file_path):
    with open(file_path, 'r', encoding='utf-8') as f:
        data = f.read()

    # 1. 修改包名：在原字串後加上 .mod
    data = re.sub(r"(appPackageName\s*=\s*'[^']+)'", r"\1.mod'", data)

    # 2. 修改顯示名稱：首字母加上中括號
    def label_replacer(match):
        return f"appName = '{smm_app_name(match.group(1))}'"
    
    data = re.sub(r"appName\s*=\s*'([^']+)'", label_replacer, data)

    with open(file_path, 'w', encoding='utf-8') as f:
        f.write(data)


def patch_play_games_version(build_file, android_build_file):
    with open(android_build_file, 'r', encoding='utf-8') as f:
        android_build = f.read()

    dependency = r'(com\.google\.android\.gms:play-services-games-v2:)\+'
    if not re.search(dependency, android_build):
        return

    with open(build_file, 'r', encoding='utf-8') as f:
        build = f.read()

    match = re.search(r'appAndroidMinSDK\s*=\s*(\d+)', build)
    if not match:
        raise RuntimeError('Unable to determine appAndroidMinSDK')
    app_min_sdk = int(match.group(1))

    with urlopen(f'{PLAY_GAMES_MAVEN}/maven-metadata.xml', timeout=30) as response:
        metadata = ET.fromstring(response.read())

    compatible_version = None
    for version_node in reversed(metadata.findall('./versioning/versions/version')):
        version = version_node.text
        aar_url = f'{PLAY_GAMES_MAVEN}/{version}/play-services-games-v2-{version}.aar'
        with urlopen(aar_url, timeout=30) as response:
            with ZipFile(BytesIO(response.read())) as aar:
                manifest = ET.fromstring(aar.read('AndroidManifest.xml'))

        uses_sdk = manifest.find('uses-sdk')
        android_min_sdk = uses_sdk.get(
            '{http://schemas.android.com/apk/res/android}minSdkVersion', '1'
        )
        if int(android_min_sdk) <= app_min_sdk:
            compatible_version = version
            break

    if not compatible_version:
        raise RuntimeError(f'No Play Games Services version supports minSdk {app_min_sdk}')

    android_build = re.sub(
        dependency, rf'\g<1>{compatible_version}', android_build
    )
    with open(android_build_file, 'w', encoding='utf-8') as f:
        f.write(android_build)

    print(
        f'Using play-services-games-v2:{compatible_version} '
        f'for minSdk {app_min_sdk}'
    )


def patch_proguard(file_path, game_package):
    with open(file_path, 'r', encoding='utf-8') as f:
        data = f.read()

    rules = (
        '-keep class com.spd.mod.** { *; }',
        '-keep class com.spd.mod.mechanics.ModDebug { *; }',
        '-keep class com.spd.mod.mechanics.ModDebug$* { *; }',
        '-keep class com.spd.mod.mechanics.ModAssassin { *; }',
        '-keep class com.spd.mod.mechanics.ModAssassin$* { *; }',
        '-keep class com.spd.mod.mechanics.ModFlash { *; }',
        '-keep class com.spd.mod.mechanics.ModFlash$* { *; }',
        '-keep class com.spd.mod.mechanics.ModParryRiposte { *; }',
        '-keep class com.spd.mod.mechanics.ModParryRiposte$* { *; }',
        '-keep class com.spd.mod.journal.WndParryRiposteInfo { *; }',
        '-keep class com.spd.mod.journal.WndParryRiposteInfo$* { *; }',
        '-keep class com.spd.mod.mechanics.ModEnemySurge { *; }',
        '-keep class com.spd.mod.mechanics.ModEnemySurge$* { *; }',
        '-keep class com.spd.mod.journal.WndEnemySurgeInfo { *; }',
        '-keep class com.spd.mod.journal.WndEnemySurgeInfo$* { *; }',
        '-keep class com.spd.mod.mechanics.ModLootBuff { *; }',
        '-keep class com.spd.mod.mechanics.ModLootBuff$* { *; }',
        '-keep class com.spd.mod.mechanics.ModLootStorage { *; }',
        '-keep class com.spd.mod.mechanics.ModLootStorage$* { *; }',
        '-keep class com.spd.mod.mechanics.ModLoot { *; }',
        '-keep class com.spd.mod.mechanics.ModLoot$* { *; }',
        '-keep class com.spd.mod.mechanics.ModItemKind { *; }',
        '-keep class com.spd.mod.mechanics.ModItemKind$* { *; }',
        '-keep class com.spd.mod.mechanics.ModItemOrder { *; }',
        '-keep class com.spd.mod.mechanics.ModItemOrder$* { *; }',
        '-keep class com.spd.mod.items.WndModLoot { *; }',
        '-keep class com.spd.mod.items.WndModLoot$* { *; }',
        '-keep class com.spd.mod.items.Mod** { *; }',
        '-keep class com.spd.mod.mechanics.ModBlast { *; }',
        '-keep class com.spd.mod.mechanics.ModBlast$* { *; }',
        '-keep class com.spd.mod.mechanics.ModSight { *; }',
        '-keep class com.spd.mod.mechanics.ModSight$* { *; }',
        # ModAssassinate resolves the target fork's Preparation action visual
        # reflectively. Android release builds may otherwise let R8 rename these
        # symbols and force the tag icon onto its BuffIcon fallback, while the
        # unminified desktop JAR keeps working.
        f'-keep class {game_package}.ui.HeroIcon {{ *; }}',
        f'-keep class {game_package}.ui.ActionIndicator {{ *; }}',
        f'-keep interface {game_package}.ui.ActionIndicator$Action {{ *; }}',
        f'-keepclassmembers class {game_package}.levels.Terrain {{ public static final int *; }}',
        # Optional native key API queried by Autorun.
        f'-keep class {game_package}.journal.Notes {{ public static int keyCount({game_package}.items.keys.Key); }}',
        f'-keep class {game_package}.items.keys.*Key {{ public <init>(int); }}',
        # Autorun and Assassinate verify that the map is in normal input mode.
        f'-keepclassmembers class {game_package}.scenes.GameScene {{ static *** cellSelector; static *** defaultCellListener; }}',
        # ModBuffIconCompat resolves semantic buff icons by public field name.
        # Source-build release shrinking must preserve those target fields;
        # binary injection still uses its existing runtime fallback behavior.
        f'-keepclassmembers class {game_package}.ui.BuffIndicator {{ public static final int *; }}',
    )
    missing = [rule for rule in rules if rule not in data]
    if missing:
        data = data.rstrip() + (
            '\n\n# Keep SMM binary-injection payload stable\n'
            + '\n'.join(missing)
            + '\n'
        )

    with open(file_path, 'w', encoding='utf-8') as f:
        f.write(data)


def patch_manifest(file_path):
    with open(file_path, 'r', encoding='utf-8') as f:
        data = f.read()

    # 3. 新增外部儲存權限
    permissions = (
        '\t<uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" />\n'
        '\t<uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE" />\n'
        '\t<uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE" />\n'
    )
    if 'MANAGE_EXTERNAL_STORAGE' not in data:
        data = data.replace('\t<application', permissions + '\t<application', 1)

    with open(file_path, 'w', encoding='utf-8') as f:
        f.write(data)

if __name__ == '__main__':
    if len(sys.argv) > 2:
        raise SystemExit('usage: patch_android.py [SPD_ROOT]')

    root = sys.argv[1] if len(sys.argv) == 2 else 'spd_src'
    build_file = f'{root}/build.gradle'
    android_build_file = f'{root}/android/build.gradle'

    game_package = detect_game_package(root)
    print(f'Target SPD-family package: {game_package}')

    patch_gradle(build_file)
    patch_play_games_version(build_file, android_build_file)
    patch_proguard(f'{root}/android/proguard-rules.pro', game_package)
    patch_manifest(f'{root}/android/src/main/AndroidManifest.xml')
