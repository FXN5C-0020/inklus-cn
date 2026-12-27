# 港语通 — 简体中文 / 香港粤语 / 英文互译与音频朗读

> 独立分支：`cantonese-translator`（与 `main` 分支的 Inklus 主应用完全隔离）

## 软件简介

**港语通（Hong Kong Cantonese Translator）** 是一款支持 **简体中文 ↔ 香港粤语 ↔ 英文三语互译**、带 **港式口语化转换、粤语拼音（Jyutping）与双通道音频输出（TTS）** 的轻量级翻译器。

- **单文件 HTML 应用**：[`app/src/main/assets/index.html`](app/src/main/assets/index.html)
- **Android WebView + 原生 TTS 封装**：[`app/src/main/java/com/inklus/cantonesetranslator/MainActivity.kt`](app/src/main/java/com/inklus/cantonesetranslator/MainActivity.kt)
- **GitHub Actions 自动构建发布**：[`.github/workflows/build_cantonese_apk.yml`](.github/workflows/build_cantonese_apk.yml)

## 主要特性

1. **三语互译 & 三语同显**：支持 `简体中文`、`香港粤语`、`English` 及自动检测，可同时展示另外两种语言结果。
2. **港式口语 / 书面繁体切换**：内置高频港式白话规则与简繁转换。
3. **粤语拼音（Jyutping）标注**：自动显示声调拼音，便于学习和跟读。
4. **双通道音频输出**：
   - Android APK 优先使用系统 `TextToSpeech`（`zh-HK` / `zh-CN` / `en-US`）
   - 若设备缺失香港粤语语音包，自动切换在线港音音频（`MediaPlayer` 流式播报）
   - 网页版优先使用 Web Speech API，缺失港音时回退在线音频
   - 支持慢速跟读（0.7×）、语速滑块与翻译后自动朗读
5. **离线常用语 & 本地记录**：内置 42 条香港日常高频场景常用语（问候、茶餐厅、交通、购物、职场、求助），以及本地历史与收藏功能。
6. **深浅色主题自适应**：Android 端同步系统状态栏与导航栏色调。

## 编译说明

推送到 `cantonese-translator` 分支或推送 `cantonese-v*` 标签后，GitHub Actions 会自动：
1. 生成签名 keystore 并执行 `gradle assembleRelease`
2. 上传 APK 与独立 HTML 到 Workflow Artifacts
3. 发布到 GitHub Releases（标签 `cantonese-v1.0.0`），附带完整说明与下载资源
