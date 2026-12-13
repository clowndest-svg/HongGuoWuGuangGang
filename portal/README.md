# 软件发布中心门户（`portal/`）说明

纯静态 Vue 3 + TypeScript 门户，托管于已有 `hongguotv-ota` Nginx 容器（额外内存占用几乎为 0 MB）。

## 如何新增第 2、第 3 款自研软件
1. 将软件图标放入 `portal/public/assets/apps/<appId>-icon.png`。
2. 在 `portal/public/data/apps.json` 的 `apps` 数组新增一条记录（填写 `id`、`name`、`subtitle`、`category`、`icon`、`description`、`highlights` 以及 `tv` / `desktop` / `mobile` 三端的 `downloadUrl`、`manifestUrl`、`installSteps`、`features`）。
3. 将对应新软件安装包与 `manifest.json` 上传至服务器后，运行 `.\tools\publish-portal.ps1` 即可全站上线。

## 如何更换长期微信收款码
执行一键脚本即可更新线上长期微信收款码（无需重新打包前端代码）：
```powershell
.\tools\upload-reward-qr.ps1 -ImagePath "C:\path\to\your-wechat-qr.jpg"
```
