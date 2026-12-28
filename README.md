# PadLink — 双安卓平板极简低延迟键鼠直连

不传视频画面、不要接收器、不要电脑、免 Root：两台平板各自看自己的原生大屏，一套蓝牙键鼠通过 5GHz 局域网/热点直连另一台平板（往返延迟约 1~3ms），支持物理键盘原生输入法打中文与剪贴板同步。

## 一、编译出 APK（GitHub Actions 2 分钟自动打包）

本机无需安装 Android SDK：
1. 在 GitHub 新建一个仓库（公开或私有均可）。
2. 将本目录推到 `main` 分支：
   ```bash
   git init -b main
   git add .
   git commit -m "init PadLink MVP"
   git remote add origin <你的仓库地址>
   git push -u origin main
   ```
3. 打开仓库的 **Actions → Build PadLink APK**，跑完单测与编译后直接下载 Artifact **`PadLink-debug-apk`** 里的 `app-debug.apk`，装到两台平板上即可。

## 二、3 步开用

1. **网络直连（延迟最低）**：任意一台平板开 **5GHz 个人热点**，另一台直接连它的热点（或两台连同一个 5GHz Wi-Fi）。
2. **被控平板**（要被控制的那台）：
   - 装并启动 **Shizuku**（无线调试免电脑一键激活）。
   - 打开 **PadLink** → 点击 **「启动被控端」** → 同意 Shizuku 授权 → 显示 `UHID 就绪` 即成功。
3. **主控平板**（连着蓝牙键鼠的那台）：
   - 打开 **PadLink** → 点击自动扫描到的另一台平板（或手动输入 IP 点「直连」）。
   - 进入控制板后点击中间区域接管键鼠，直接盯着另一台平板大屏操作；按 **`Ctrl + Alt + Q`** 切回本机。

## 三、ColorOS（OPPO / 一加）避坑

- 如遇 Shizuku 绑定或 UHID 启动报错，在被控平板 `开发者选项` 底部打开 **「禁止权限监控」**（ColorOS 15/16 中文界面如被隐藏，临时切系统语言到 English，打开最底部 `Disable system optimization` 后再切回中文，状态会保留）。
