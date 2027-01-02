## 上游同步受阻

- 上游新增提交：58 个（上游提交 `96827147`）
- 本仓库自定义提交：44 个（相对上游）

上游新增的 58 个提交与自定义代码在以下文件产生冲突，无法安全自动合并：

- `app/schemas/me.rerere.rikkahub.data.db.AppDatabase/36.json`
- `app/src/main/java/me/rerere/rikkahub/data/datastore/SettingsNormalization.kt`
- `app/src/main/java/me/rerere/rikkahub/data/db/AppDatabase.kt`
- `app/src/main/java/me/rerere/rikkahub/di/RepositoryModule.kt`

自动解决只处理"双方都只是新增内容"的 XML 冲突；其余情况需要人工判断。

### 处理方式
**方式 A（网页）**：点击本 PR 中的 “Resolve conflicts”，逐个文件解决后选择 “Commit merge”，再用 **Create a merge commit** 合并本 PR。不要使用 Squash merge，否则上游提交不会成为 main 的祖先，下次同步会重复处理。

**方式 B（本地）**
```bash
git fetch upstream
git merge 96827147c3f8eec419f0bf19c4f6be9174a73a2c
# 逐个解决冲突后：git add <文件>
./gradlew :app:testGithubDebugUnitTest
git commit && git push origin main
```

两种方式推送到 main 后都会自动构建并发布，手机端应用可通过应用内更新收到。下一次定时同步确认已追平上游后会自动关闭本 PR。

<details><summary>上游提交列表</summary>

- 96827147 chore(baselineprofile): 重新生成 baseline profile
- 69d8841b fix(chat): 修复从会话底部上滑时卡顿
- ba17b460 fix(ai): Responses API 系统提示词改用 developer 消息
- 5878f556 fix(web): 修复公式含 "<" 时后续内容不显示
- d86c3f8a fix(chat): 修复长按 ask_user 输入框时崩溃
- 80c0440a docs(readme): MIYU's AI 赞助位改为顶部横幅
- 7e8ec705 chore(provider): 更换 STA1N 域名
- d5ff9163 chore: bump version to 3.5.1
- 1b76bd44 fix(workspace): 修复本地和 SSH 工作区终端一直停在加载中
- 5b0ce000 fix(workspace): 清理和删除目录时不再跟随软链，避免误删共享存储
- 94a1c7f2 feat(chat): 支持打开消息里的工作区文件链接
- 090f2301 feat(chat): 支持引用消息内容回复
- c8a5486c feat(chat): 创建分支时可只带压缩后的对话
- 7c4d608b feat(workspace): 云沙箱支持交互式终端
- f7f429f4 chore: bump version to 3.5.0
- fa19282c build(deps): 升级 bettertext 至 v0.1.8
- e9ced3b5 fix(markdown): 修复块级公式渲染后无法选中复制
- a676fe05 fix(webview): 渲染进程崩溃时不再闪退，并默认开启 HTML/SVG 内嵌预览
- 4da52bd7 feat(chat): 新增自动审批，由快速模型审核需要审批的工具调用
- f9b7ba02 fix(chat): 上传文件改为按内容识别文本，不再依赖扩展名白名单
- 194e83f1 feat(chat): 长附件改为用工具按需读取
- 4768fe36 fix(skills): 避免 skill-creator 把技能写到远程工作区
- 559c1daf fix(google): 工具参数改用白名单过滤不支持的 Schema 字段
- 26c32007 fix(chat): 修复流式压缩的完整性判断和错误卡片残留
- db68fa6d feat(provider): 提供商列表支持按类别筛选
- 051caded feat(provider): 内置并推荐新希望提供商
- 7b028a40 perf(chat): 降低长对话发送和保存时的内存占用
- 179cf36b fix(chat): 修复压缩上下文长时间卡住且失败无提示
- 95a26fa4 docs(sponsor): 去掉赞助商表格介绍中的加粗
- a9295d9f docs(sponsor): 更新 APIMart 的 Logo 和介绍
- a8857476 feat(workspace): 云沙箱支持公网访问端口
- 439e2fd5 feat(workspace): 支持云沙箱工作区
- ad431bc5 feat(workspace): 支持同时绑定多个工作区
- b9d50293 fix(assistant): 修复逗号小数点语言下的数值设置
- ec23f9c3 fix(ui): 修复切换界面时键盘残留
- 1792d746 feat(memory): 支持导出和导入记忆
- ee807994 fix(provider): 补回 ChatGPT 请求的会话头
- d02925f2 fix(provider): 避免 ChatGPT 重复注册客户端
- 52073b7f feat(provider): ChatGPT 登录迁移到官方 SIWC
- 244cbe0a chore(deps): 升级依赖版本
- abf370ac feat(mcp): 支持 MCP 服务器提供的技能
- f9d2df55 feat(chat): MCP 工具调用显示服务器图标和工具标题
- 20de8ce4 feat(i18n): 统一其余 MCP 标题为「连接器 (MCP)」
- 90c6ba1a style(mcp): 重做详情页工具列表
- 0fd27306 feat(mcp): 显示服务器头像和信息，详情页支持授权与登出
- 62a77fa9 refactor(mcp): MCP 客户端从 mcp-kotlin-sdk 迁移到 mcp4k
- dc85b8ee feat(i18n): MCP 标题改为「连接器 (MCP)」
- 87a19190 feat(search): DeepSeek 置顶，不再允许添加 RikkaHub 搜索
- 9c2afcaa feat(search): 新增 AnySearch 搜索服务
- ded60289 fix(ui): 修复 diff 含超长行时崩溃
- d1398671 docs(readme): 更新云彩 AI 和 CheapAI 域名
- 920ad00c docs: Rust 设计文档迁至 rikkahub-core
- 3a6ee122 fix(ai): OpenRouter 余额核实超时的 429 自动重试
- 52656fa1 fix(web): 修复发送后置顶我的消息不生效
- 3e70c011 chore: bump version to 3.4.1
- 411cda2c feat(web): 文件夹栏支持滚轮横向滚动，发送后可置顶我的消息
- 8248807a feat(backup): S3 备份支持自定义存放路径
- a09e4dc5 fix(db): 数据库报损坏时不再删除库文件，FTS 索引损坏只重建索引

</details>
