# Security Policy

## 架構與隱私邊界 / Security & Privacy Model

- **100% 本機處理**：AdShield 不連線任何開發者伺服器，不收集、不上傳任何 DNS 查詢紀錄或裝置識別碼。
- **最小權限原則**：僅使用本機 VPN 與通知所需的標準權限，不包含廣告 SDK、分析追蹤或儲存空間讀取權限。
- **上游解析**：放行的 DNS 查詢直接透過受保護的系統 Socket 轉發至公開 DNS（`1.1.1.1` / `8.8.8.8`）。

## 通報安全漏洞 / Reporting a Vulnerability

若發現安全漏洞（例如封包解析崩潰、權限繞過或惡意規則誤導）：
- 請勿在公開 Issue 貼出可直接利用的細節。
- 請透過 GitHub 的 **Security Advisories (Private Vulnerability Reporting)** 回報，或聯繫維護者處理。
- 收到回報後會優先驗證、修復並於新版 Release 公告。
