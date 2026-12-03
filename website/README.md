# LinDo 官网

Next.js 与 Nextra 构建的官网。首页位于 `app/page.tsx`，用户文档位于 `content/`，变更记录位于 `lib/changelog.ts`。

```sh
npm install
npm run dev
npm run lint
npm run build
```

`npm run build` 会生成 Pagefind 文档搜索索引。首页从 GitHub Releases 读取正式版、包体大小和下载链接。接口暂不可用时，下载按钮指向发布页。

## 发布官网

[官网](https://lucaslus.github.io/LinDo/) 使用 GitHub Pages。`main` 上的网站改动和成功的客户端发布都会触发 [Publish website](../.github/workflows/website.yml)，重新生成下载链接和文档搜索索引。

本地运行 `NEXT_PUBLIC_BASE_PATH=/LinDo npm run build:pages` 可生成相同目录结构的静态文件，产物在 `out/`。

## 界面截图

首页、放大预览、首屏背景和仓库首页共用 `public/shots/2026-12-reader/` 中的八张 WebP。四种布局分别展示桌面、手机、展开的折叠屏和平板的浅色与深色界面，打开的是 Neo 的置顶帖 [《请不要把互联网上的戾气带来这里！》](https://linux.do/t/topic/482293)。

2026 年 12 月这组截图使用项目已有的公开话题内容离线渲染。桌面图来自当前桌面阅读器的 macOS WKWebView，浅色图展示首屏，深色图展示下滑后的话题标题。移动端使用 Android build 129 的原生界面，在模拟器中分别按手机、折叠内屏和平板的分辨率取景。分享链接的预览图位于 `public/og.png`。

运行 `npm run build` 后，可用 `npx playwright install chromium` 和 `npm run test:e2e` 验证截图布局、主题切换和放大操作。

`package.json` 中 `overrides.zod` 固定为 `4.1.12`。升级 Nextra 后，可重新验证文档 Layout 和 Pagefind 索引，再评估是否移除固定版本。
