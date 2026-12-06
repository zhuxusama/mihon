# Mihon 自定义版（封面一键下载 + 内置「已下载漫画」本地源）构建与更新指南

## 新增功能概览

1. **封面一键下载整本漫画**
   - **图源浏览页（Browse Source）**与**书架页（Library）**的网格/列表封面上均增加下载按钮。
   - 点击后自动拉取/同步最新章节列表，并将全部未下载章节加入下载队列，同时将高清封面保存为 `downloads/<图源>/<漫画>/cover.jpg`。
   - **不会自动加入书架**（保持书架整洁）。
   - 支持状态反馈：拉取中/排队中显示加载动画，全部已下载显示勾选图标，并弹出底部提示。

2. **内置「已下载漫画」本地源（`DownloadedSource` + 水位线缓存 + 磁盘删除）**
   - 在 **浏览 → 图源 → 其他** 中与「本地源」并列显示（可点击图钉置顶）。
   - 直接检索 `<存储目录>/downloads/<图源>/<漫画>/` 下的全部已下载漫画，**零拷贝、不占双倍存储空间**。
   - **持久化索引缓存 + 水位线机制**：首次打开自动建立索引缓存并记录水位线；日常打开、搜索、排序全部直读缓存，不重复全盘遍历。右上角刷新按钮支持**手动增量扫描（按水位线跳过未变更目录）**，溢出菜单支持**全量遍历下载目录**与**查看缓存与水位线状态**。
   - **封面一键删除**：在「已下载漫画」封面右下角（列表模式在右侧）点击删除图标并二次确认后，自动取消残留下载队列、彻底删除本地下载文件夹、同步移除缓存并刷新下载索引。
   - 自动读取 `cover.jpg`（缺失时自动取第一章首页）与每话内置的 `ComicInfo.xml` 元数据，完全离线阅读，支持按最新下载时间/名称排序和搜索。

---

## 一、首次部署到你自己的 GitHub Fork（推荐）

### 1. Fork 官方仓库
在 GitHub 打开 `https://github.com/mihonapp/mihon`，点击右上角 **Fork** 到你自己的账号（假设为 `<你的用户名>/mihon`）。

### 2. 生成固定签名密钥（强烈推荐，用于后续免卸载直接覆盖升级）
在装有 JDK 的电脑上（或任意 Linux/macOS/Windows 终端）运行：

```bash
keytool -genkeypair -v \
  -keystore custom-mihon.keystore \
  -alias mihon \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000
```

将生成的 keystore 转为 Base64 文本（PowerShell）：

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("custom-mihon.keystore")) | Set-Clipboard
```

### 3. 在你的 GitHub Fork 仓库配置 4 个 Secrets
打开你的仓库 → **Settings** → **Secrets and variables** → **Actions** → **New repository secret**，依次添加：

| Secret 名称 | 填写内容 |
| :--- | :--- |
| `SIGNING_KEY` | 上一步转换得到的 keystore Base64 文本 |
| `KEY_STORE_PASSWORD` | 生成密钥时输入的密钥库密码 |
| `ALIAS` | `mihon`（或你自定义的 alias） |
| `KEY_PASSWORD` | 密钥密码（通常与密钥库密码相同） |

> 即使暂时不配这 4 个 Secret，工作流仍可编译出测试 APK，但以后更新将无法覆盖安装。

### 4. 将本目录代码推送到你的 Fork
先在本地把本目录改为你的 Fork 远程地址并提交推送（注意本地为浅克隆，建议直接在你本地克隆自己的 Fork 后应用改动，或按下面方式操作）：

```powershell
cd C:\!py\mihon
git checkout -b custom-cover-download
git add -A
git commit -m "feat: add cover quick-download and built-in downloaded manga source"
git remote set-url origin https://github.com/<你的用户名>/mihon.git
# 若提示 shallow update not allowed，先执行：git fetch --unshallow
git push -u origin custom-cover-download:main
```

*(也可以用 `git format-patch` 或在自己克隆的 Fork 上直接拷贝这些新增/修改文件后 `git push`。)*

---

## 二、后续 Mihon 官方更新时如何一键重新打包

以后只要官方 `mihonapp/mihon` 发布了新版本：

1. 打开你自己的 GitHub Fork 仓库 → **Actions** → 左侧选择 **Custom Sync & Build APK**。
2. 点击右侧 **Run workflow**（保持 `sync_upstream` 和 `publish_release` 勾选）→ 点击绿色的 **Run workflow**。
3. 等待约 5–10 分钟，在仓库右侧 **Releases** 页面直接下载 `mihon-custom-vX.Y.Z-arm64-v8a.apk`，手机上**直接覆盖安装**即可（书架、阅读记录、已下载文件全部保留）。

> **小提示**：如果某次官方更新同时改动了 `.github/workflows/*`，可以在仓库首页先点一次 GitHub 自带的 **Sync fork → Update branch**，再点 **Run workflow**（取消勾选 `sync_upstream` 或保持勾选均可）。
> 只有当官方大重构恰好改动到相同的几行钩子代码、提示 `Merge conflict` 时，才需要手动解决冲突。
