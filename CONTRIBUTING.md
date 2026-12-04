# Contributing to AdShield

感謝你願意協助改進 **AdShield**！  
*Thank you for contributing to AdShield!*

## 回報問題或規則建議 / Issues

請使用對應的 Issue 表單：
- **回報 Bug**：提供 Android 版本、裝置型號、重現步驟與相關 DNS 紀錄。
- **規則補充 / 誤擋回報**：提供完整網域名稱、受影響的 App 名稱，以及確認是否會影響登入、金流或深連結。
- **功能建議**：簡述使用情境與是否會增加額外敏感權限或耗電。

## 提交 Pull Request / Pull Requests

1. Fork 本倉庫並從 `main` 建立功能分支（例如 `feat/...`、`fix/...`、`rules/...`）。
2. 保持精簡原則：
   - 不引入非必要的第三方依賴。
   - 不申請額外敏感權限（如 `QUERY_ALL_PACKAGES`、聯絡人、定位等）。
   - 新增至 `res/raw/blocklist.txt` 的網域不可誤擋常見認證、CDN 或 App 主功能。
3. 提交前請在本機跑完 `./build.sh`，確認編譯、簽章與 `DnsPacketTest` / `BlocklistTest` 全部通過。
4. 發起 PR 後，所有必需的 CI 檢查（`build-and-test`）都必須通過；本倉庫已啟用 **Auto-merge**，經審核核准且 CI 綠燈後即可自動合併並清理分支。
