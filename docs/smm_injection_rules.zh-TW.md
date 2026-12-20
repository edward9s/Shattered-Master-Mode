# Shattered Master Mode Binary Injection 開發規範

[English](smm_injection_rules.md)

## 模式

Injection Kit 用於已編譯完成的 SPD 衍生 APK 或 JAR。

完整 SMM：

```bash
python inject_apk.py TARGET.apk
python inject_jar.py TARGET.jar
```

針對老舊或高度修改 fork 的最小注入：

```bash
python inject_apk.py TARGET.apk --ankh-only
python inject_jar.py TARGET.jar --ankh-only
```

`--ankh-only` 保證的核心只有：

- `ModAnkh`
- `ModLastStand`，包含 `ModLastStandTag` / runtime tag layout
- Store / Loot / Debug Console 所需相依

新角色在 `Dungeon.init()` 的 `HeroClass.initHero(Hero)` 完成後，會直接透過 `Buff.affect()` 附加 ModLastStand 與最終成功注入的所有選配 Buff。沿用每個 Buff 原始預設值；不在讀檔、換層或復活時重複附加。不再發放 ModAnkh 道具，但保留其類別與 Debug Console 取得方式。Full SMM 不受影響。

另外會盡力加入六個選配 Buff：

- `ModParryRiposte`：完整 dependency closure 相容時才加入。有 accuracy/evasion 判定的攻擊走 selected `Char.hit(...)`；繞過 hit、直接進入 damage 的攻擊則在基底 `Char.damage(int,Object)` 與 Char 子類 override 走 `resolveDirectDamage(...)`。每次 hit check 先觀察並排入 Riposte，再由 Force Hit 覆蓋 Parry 結果，最後才決定是否強制 miss。實作不再依賴 Hero/Mob Focus、Champion API 或各 fork 的 Focus 行為；direct-damage Parry 刻意只接受 marker source，只有 source-marker class 由當下正在執行的 Char 子類擁有時，才允許用 Actor scheduler 推回 attacker。單純把 Char 本身當成 damage source 不算直接攻擊，因此爆炸、死亡效果、落石、陷阱、Buff/Blob 與延遲環境傷害都不可招架。Parry 成功後，`defenseVerb()` 顯示 call site 只負責 `parried` 文字與 `HIT_PARRY` 音效，非 SMM Parry 則保持 target 原本的 virtual `defenseVerb()` 行為。
- `ModInstantKill`：沿用唯一 terminal `Char.attack()` 的入口與返回掛鉤，先完成原生攻擊演出。命中即死；若攻擊失敗但攻擊者同時啟用 Force Hit，也執行即死，並對可見目標補充通用命中音效。保留原生返回值。Force Hit 單獨使用仍尊重無敵判定，不新增宿主掛鉤或 attackProc fallback。
- `ModForceHit` 才擁有 selected hit-check capability；`ModInstantKill` 不再依賴它。已知 direct ABI 依方法是否存在且可安全 patch 來採用：先 `Char.hit(Char, Char, float, boolean)`，再舊版 `Char.hit(Char, Char, boolean)`。只有兩種 direct ABI 都不存在時，才從 terminal `Char.attack()` structural trace 唯一可辨識的 static boolean helper。source、APK、JAR 都採相同 direct-first 規則；有歧義時 fail closed。
- `ModAssassinate`：完整 runtime UI / combat dependency closure 相容時才加入。側邊 Tag 與 map long-press layer 都在 runtime 自行掛載，不需要額外 patch `GameScene` 或 `Char`。
- `ModAutorun`：只對英雄生效。Run、Clear 與 Combo 隨角色存檔。Combo 預設關閉，只控制自動暗殺，與瞬移分離。透過共用介面 `ModAutoAttack` 使用已啟用的暗殺與閃現，注入時兩個選配 Buff 各自驗證。執行時無法確認地圖輸入模式就停止。
- Autorun 的操作、限制與執行期相依詳見 [Autorun](autorun.md)。
- Autorun 飾品煉金是執行期選用能力：以反射解析原生觸媒、持久化候選清單、配方、生成器與能量介面，不直接依賴飾品或煉金箱類別，也不修改宿主煉金類別。介面缺失時僅停用此操作；煉金箱介面不相容時仍可使用已知煉金壺。
- `ModEnemySurge`：gameplay + 設定視窗 dependency closure 相容時才加入。不需要額外 patch 敵人生成流程。新版 Level API 以 runtime reflection 使用 `mobLimit()` / `mobCount()` / `spawnMob(...)`；Ark/舊 fork 若沒有這些 helper，改用 `nMobs()`、既有 `mobs` 集合，以及 `createMob()` + `randomRespawnCell(...)`。因此 optional compatibility 不得硬連結只存在於新版 SPD 的 spawn helper。Source build、APK、JAR 都直接使用 `BuffIndicator` click bridge；舊的 Enemy Surge transparent overlay 已移除。

六者都可透過 Debug Console 的 `affect ModParryRiposte` / `affect ModInstantKill` / `affect ModForceHit` / `affect ModAssassinate` / `affect ModAutorun` / `affect ModEnemySurge` 套用。最小注入仍不安裝完整 SMM 選單。

## Injection Kit

Artifact 名稱為 `SMM-m<version>-InjectKit.zip`。Injector script 與 donor APK/JAR 必須放在一起。

只要注入 payload 內的 Java class 有變更，就要重新 build Injection Kit；只修改 injector Python 則不需要重建 donor。

## APK 簽章金鑰

APK injector 第一次需要簽章時，會在 `smm-inject-donor.apk` 旁建立 `smm-inject.keystore`，之後的 APK 注入會持續重用同一個 keystore。

如果希望之後注入的新 APK 能直接更新手機上已安裝、且 package name 相同的舊注入 APK，請保留這個檔案。若刪除 keystore 或改用另一把金鑰，Android package 簽章就會改變，通常必須先解除安裝舊 APK，才能安裝新簽章的 APK。

升級到新版本並重新解壓 Injection Kit 時，如果需要維持簽章連續性，請先把原本的 `smm-inject.keystore` 複製到新的 kit 目錄，再執行 `inject_apk.py`。這個 keystore 只應保留在本機，不要 commit 到 repository，也不要打包進公開 artifact。

JAR 注入不使用這把 APK 簽章金鑰。

## 相容性規則

- Last Stand 在 source、完整與最小 APK/JAR 注入中，使用兩個共通死亡掛鉤：`Char.damage` 內的虛擬死亡呼叫，以及 `Hero.die(Object)` 或 `Hero.die()` 入口。兩者都在執行原生死亡方法前呼叫 `ModLastStand.preventDeath(Char)`。所有持有者均不再附加隱藏護盾。未持有 Buff 時，維持原生虛擬死亡呼叫與清理流程。非英雄角色於 `Char.damage` 外的劇情性死亡維持原生行為。若任一必要掛鉤或 donor 方法不存在，停止注入，不可默默省略核心保護。
- APK 注入時，任何已放入 first-dex overlay 的 target class 都必須從其原始 target DEX 移除；不得同時保留 overlay 與原始 target DEX 的同 descriptor class。只允許重組「刪除 shadowed class」的受影響 DEX，不得往原 DEX 新增 class/reference；如此 index 只可能維持或下降，避免 jumbo index 風險，並確保 Ark 類 inherited-static `Eye.hit(...)` / `YogFist$BrightFist.hit(...)` 不會解析回原版 `Char.hit(...)`。

- 以 target 實際編譯後的 API 為準，不以版本號推測相容性。
- Fork package name 不同時，重新對應 SPD package reference。
- ABI dependency 無法可靠解析時直接停止，不猜測、不硬塞。
- 不複製任意 donor-only 或混淆 class 來掩蓋 compatibility error。
- `--ankh-only` 必須保持精簡；ModAnkh + ModLastStand 與 Store / Loot / Debug Console 是保證核心，Parry/Riposte、Instant Kill、Force Hit、Assassinate、Autorun 與 Enemy Surge 是選配，不能因選配失敗拖垮核心注入。
- 「選配」不代表消極放棄。APK/JAR 的 Parry 與 Force Hit 共用 direct-first、structural-fallback 的 selected hit-hook 規則。Parry/Riposte 需要安全的 selected hit-check，並在 target source 有 Char 子類 `damage(int,Object)` override 時安全 patch 這些入口；只有 Instant Kill 需要唯一 terminal `Char.attack()`；Force Hit 只需要 selected hit-check。
- `--ankh-only` 會把 Parry/Riposte、Instant Kill、Force Hit、Assassinate、Autorun 與 Enemy Surge（包含各自的設定 UI）視為完整的選配 dependency closure 驗證。若某功能的 UI 或 target API 相依不相容，就在 patch `BuffIndicator` 前跳過整個選配功能；不得讓 click bridge 或新角色初始化掛鉤引用已被省略的 payload class。
- Mod 系列 action 文字維持直接由程式碼提供。source build、APK、JAR 若遇到舊版 `WndUseItem` 繞過 `Item.actionName()`、直接呼叫 `Messages.get(...)`，應只對該 legacy call site 做 ABI bridge，讓 `ac_*` 重新走 target 已存在的虛擬 `Item.actionName(action, hero)`；不要為 ModAnkh 修改 `items*.properties`。
- 可設定的 SMM buff 在 source build、APK injection、JAR injection 都共用直接 `BuffIndicator` bridge：短按呼叫該 buff 自己的 `open()` / `openInfo()`，長按保留 target 原本的 buff info 行為。Full SMM 處理 Last Stand、Parry/Riposte、Instant Kill、Force Hit、Assassinate、Autorun、Enemy Surge；`--ankh-only` 固定處理 Last Stand，並只加入通過相容性檢查的 Parry/Riposte / Instant Kill / Force Hit / Assassinate / Autorun / Enemy Surge。`ModTotalInfoOverlay` 已移除；`ModLastStandTag` 屬於 narrow Last Stand 的保證核心。
- source build、APK injection、JAR injection 的 Parry/Riposte 都採同一組兩層通用戰鬥入口：有命中判定的攻擊走 selected `Char.hit(...)`；fork 自訂、繞過 hit 而直接呼叫 `damage(int,Object)` 的攻擊，則在基底 `Char.damage` 與所有 Char 子類實際宣告的 `damage` method entry 掛 `ModParryRiposte.resolveDirectDamage(...)`。direct-damage Parry 不從 `src instanceof Char` 推定 attacker；只有 Char-owned source marker 在該 Char 同步執行期間才允許 scheduler inference，因此爆炸、落石、陷阱、延遲 Buff/Actor 與其他環境傷害維持不可招架；不得以 Talulah/Yog/Eye 等 boss 名稱特判。Parry 是否成立只取決於 defender 是否實際持有啟用中的 `ModParryRiposte`。selected hit 本身只 patch `Char.hit`；不得再 canonicalize `Eye.hit(...)`、子類 inherited-static owner 等 call site，shadow pruning 已保證 patched Char 是唯一的 Char 定義。APK/JAR 的 Parry 文字只改寫「同一 method 內確實呼叫 selected hit path」的 `defenseVerb()` call site；source build 可使用較寬的 presentation bridge，因為沒有 pending Parry 時 helper 會直接退回 target 原本的 virtual `defenseVerb()`。selected hit path 包含 `Char` 自己宣告、最終轉呼 selected hit 的 static boolean wrapper/overload（例如 legacy `hit(Char,Char,boolean)` 轉呼 modern `hit(Char,Char,float,boolean)`）；不得 canonicalize inherited-static owner，也不得把子類自己隱藏宣告的 static hit 視為 alias。每次 hit check 先執行 `ModParryRiposte.onHitCheck(attacker, defender)`，讓 Riposte 先觀察並排程，再由 Force Hit 覆蓋 Parry 結果。Instant Kill 才保留 terminal `Char.attack()` hook。
- 存檔匯入匯出不得硬連結會隨 SPD 世代變動的 desktop 檔案 API；`FileUtils.getFileHandle(...)`、舊式 `FileUtils.getDir(...)` 與 backing `File` 應在 runtime 解析。Android 與 Desktop 固定使用 `Documents/spd_saves/<app name>/` snapshot。source build 的兩平台名稱都來自 `appName`；APK injection 直接改寫 literal Android application label，JAR injection 則以相同的 SMM 方括號規則改寫 `Specification-Title`。若 application name 缺失或有歧義就 fail closed，不得退回猜 package、JAR 檔名或 target 原本的 desktop save path。
- Debug Console 指令可能觸發 target 本身既有的 bug；不要為了讓指令表面成功而順便修改無關的 target 遊戲邏輯。

## 目前命名

刺客 Buff class 已改名為 `ModAssassinate`。舊的 `ModAssassinBuff` 已移除，不保留相容 alias。

## 驗證

代表性 APK/JAR 測試只能證明該 target 的靜態注入通過；必要核心 ABI 無法安全適配時應 fail closed。選配功能則應先嘗試安全的結構式適配，以及既有且明確的 fallback；兩者都不可行時，只跳過該選配功能。
