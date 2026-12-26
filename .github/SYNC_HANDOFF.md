## 上游同步受阻

- 上游新增提交：11 个（上游提交 `87a19190`）
- 本仓库自定义提交：44 个（相对上游）

上游新增的 11 个提交与自定义代码在以下文件产生冲突，无法安全自动合并：

- `app/src/main/java/me/rerere/rikkahub/di/RepositoryModule.kt`

自动解决只处理"双方都只是新增内容"的 XML 冲突；其余情况需要人工判断。

### 处理方式
**方式 A（网页）**：点击本 PR 中的 “Resolve conflicts”，逐个文件解决后选择 “Commit merge”，再用 **Create a merge commit** 合并本 PR。不要使用 Squash merge，否则上游提交不会成为 main 的祖先，下次同步会重复处理。

**方式 B（本地）**
```bash
git fetch upstream
git merge 87a1919018db8dd2708da408d8706129b4b01d96
# 逐个解决冲突后：git add <文件>
./gradlew :app:testGithubDebugUnitTest
git commit && git push origin main
```

两种方式推送到 main 后都会自动构建并发布，手机端应用可通过应用内更新收到。下一次定时同步确认已追平上游后会自动关闭本 PR。

<details><summary>上游提交列表</summary>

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
