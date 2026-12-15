## 上游同步受阻

- 上游新增提交：8 个（上游提交 `3e5c0f28`）
- 本仓库自定义提交：38 个（相对上游）

上游新增的 8 个提交与自定义代码在以下文件产生冲突，无法安全自动合并：

- `app/schemas/me.rerere.rikkahub.data.db.AppDatabase/35.json`
- `app/src/main/java/me/rerere/rikkahub/data/db/AppDatabase.kt`
- `app/src/main/java/me/rerere/rikkahub/data/db/AppDatabaseFactory.kt`
- `app/src/main/java/me/rerere/rikkahub/data/db/migrations/Migration_34_35.kt`
- `app/src/main/java/me/rerere/rikkahub/service/ChatService.kt`
- `app/src/main/java/me/rerere/rikkahub/utils/UpdateChecker.kt`

自动解决只处理"双方都只是新增内容"的 XML 冲突；其余情况需要人工判断。

### 处理方式
**方式 A（网页）**：点击本 PR 中的 “Resolve conflicts”，逐个文件解决后选择 “Commit merge”，再用 **Create a merge commit** 合并本 PR。不要使用 Squash merge，否则上游提交不会成为 main 的祖先，下次同步会重复处理。

**方式 B（本地）**
```bash
git fetch upstream
git merge 3e5c0f2880c9da163f8d3c7685601b2878e7909d
# 逐个解决冲突后：git add <文件>
./gradlew :app:testGithubDebugUnitTest
git commit && git push origin main
```

两种方式推送到 main 后都会自动构建并发布，手机端应用可通过应用内更新收到。下一次定时同步确认已追平上游后会自动关闭本 PR。

<details><summary>上游提交列表</summary>

- 3e5c0f28 feat(provider): 内置并推荐砂糖酒馆提供商
- 526cc33d fix(provider): Codex 客户端版本升到 0.177.4
- 077924ae chore: bump version to 3.4.0
- 4e57c830 feat(chat): 用量详情改为底部 Sheet 显示
- af8901ee fix(a11y): 本地化 TalkBack 朗读的英文标签
- 9d93b250 fix(chat): 导出多选工具栏补充无障碍播报和按钮标签
- 1af0dbdb fix(search): 修复大段 Custom JS 脚本编辑时卡死
- 3fd69c84 feat(chat): 新增 IM 模式首页，会话不再按助手拆分 (#2432)

</details>
