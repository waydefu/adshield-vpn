# Security Policy

## 架構與隱私邊界 / Security & Privacy Model

- **100% 本機處理**：AdShield 沒有自己的伺服器，不收集、不上傳任何 DNS 查詢紀錄或裝置識別碼。唯一的非 DNS 連線是使用者手動按「檢查規則更新」時，以 HTTPS 讀取本倉庫的 `rules/manifest.json` 與規則檔（`raw.githubusercontent.com`）。
- **最小權限原則**：僅使用本機 VPN 與通知所需的標準權限，不包含廣告 SDK、分析追蹤或儲存空間讀取權限。
- **上游解析**：放行的 DNS 查詢透過受保護的系統 Socket 轉發至使用者選擇的上游（預設 `1.1.1.1`／`8.8.8.8`，可改用 Cloudflare／Google 的 DoT、DoH 或自訂 DoT）；加密上游失敗時不會默默回退明文。

## 通報安全漏洞 / Reporting a Vulnerability

若發現安全漏洞（例如封包解析崩潰、權限繞過或惡意規則誤導）：
- 請勿在公開 Issue 貼出可直接利用的細節。
- 請透過 GitHub 的 **Security Advisories (Private Vulnerability Reporting)** 回報，或聯繫維護者處理。
- 收到回報後會優先驗證、修復並於新版 Release 公告。
