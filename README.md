# SignInput Android 客户端

> **版本**：MVP Skeleton v0.1  
> **架构文档**：`/echo/docs/arch/Evolved_ARCH_v1.2.md`  
> **包名**：`com.signinput.ime`  
> **平台**：Android 7.0+ (API 24)，Target API 34

---

## 项目结构

```
client-android/
├── app/
│   ├── src/main/
│   │   ├── java/com/signinput/ime/
│   │   │   ├── SignInputApplication.kt      # Application 入口，初始化 Timber/Sentry
│   │   │   ├── SignInputIME.kt              # 输入法服务核心入口
│   │   │   ├── ui/
│   │   │   │   ├── keyboard/
│   │   │   │   │   └── KeyboardViewController.kt  # 键盘视图（HeliBoard 集成占位）
│   │   │   │   ├── preview/
│   │   │   │   │   └── PreviewViewController.kt   # Compose 预览栏
│   │   │   │   ├── PermissionRequestActivity.kt   # 透明权限申请 Activity
│   │   │   │   └── SettingsActivity.kt            # 设置页面 + Launcher
│   │   │   ├── core/
│   │   │   │   ├── GapBuffer.kt             # 线程安全文本缓冲区（§4.6）
│   │   │   │   ├── OptimizeEngine.kt        # 四级缓存 + LLM 优化引擎
│   │   │   │   ├── RuleEngine.kt            # 规则引擎（离线降级兜底）
│   │   │   │   └── VoiceController.kt       # 语音录制控制器
│   │   │   ├── data/
│   │   │   │   ├── local/
│   │   │   │   │   ├── SignInputDatabase.kt # Room + SQLCipher 数据库（§4.5）
│   │   │   │   │   ├── Daos.kt              # 所有 Room DAO 接口
│   │   │   │   │   └── entity/
│   │   │   │   │       └── Entities.kt      # 数据实体（cache/queue/prefs/template）
│   │   │   │   ├── remote/
│   │   │   │   │   ├── ApiClient.kt         # OkHttp + Retrofit 客户端
│   │   │   │   │   ├── ApiService.kt        # Retrofit 接口定义（§6.1 §6.3）
│   │   │   │   │   ├── ApiModels.kt         # 请求/响应数据模型
│   │   │   │   │   └── AuthInterceptor.kt   # JWT Token 注入拦截器
│   │   │   │   └── model/
│   │   │   │       └── OptimizeResult.kt    # 客户端内部优化结果模型
│   │   │   ├── security/
│   │   │   │   ├── KeystoreManager.kt       # Android Keystore 密钥管理
│   │   │   │   └── CertificatePinner.kt     # 证书固定（限时宽松模式 §4.7）
│   │   │   └── util/
│   │   │       ├── InputMode.kt             # 输入模式枚举（§12.1）
│   │   │       └── ErrorCodes.kt            # API 错误码常量（§12.2）
│   │   ├── res/
│   │   │   ├── values/strings.xml
│   │   │   ├── values/themes.xml
│   │   │   └── xml/
│   │   │       ├── method.xml               # 输入法元数据
│   │   │       ├── backup_rules.xml         # 备份规则（排除加密数据库）
│   │   │       └── data_extraction_rules.xml
│   │   └── AndroidManifest.xml
│   └── build.gradle.kts
├── gradle/
│   ├── libs.versions.toml                   # 依赖版本目录
│   └── wrapper/
├── build.gradle.kts
├── settings.gradle.kts
└── gradle.properties
```

---

## 关键架构实现

### GapBuffer 线程安全模型（ARCH §4.6）

```
主线程 → bufferHandler.post → GapBufferThread（串行写入）
                                     ↓
                              textVersion.incrementAndGet()
                                     ↓
OptimizeEngine（IO 线程）读取快照 → 比对版本号 → 丢弃/应用
```

- 所有 GapBuffer 写操作通过 `HandlerThread` 串行化
- `AtomicInteger textVersion` 版本号乐观锁
- 语音模式与键盘输入互斥

### SQLCipher 加密边界（ARCH §4.5）

| 表 | 加密 | 原因 |
|----|------|------|
| `offline_queue` | ✅ | 用户原始文本 |
| `cache` | ✅ | 输入原文 + 优化结果 |
| `user_preferences` | ✅ | 可推断听障身份 |
| `template_library` | ❌ | 公共数据 |

### 证书固定宽松模式（ARCH §4.7）

- 最长 72 小时
- 每 6 小时自动尝试恢复严格模式
- 上报 Sentry `cert_pinning_fallback` 事件

---

## 开发阶段 TODO

### M1（第 1-2 周）
- [ ] HeliBoard Fork 集成（替换 `KeyboardViewController` 中的占位）
- [ ] POC-1：5 款机型验证 Compose + HeliBoard 兼容性（§11.1）
- [ ] POC-2：RECORD_AUDIO 权限透明 Activity 方案验证
- [ ] POC-3：HandlerThread 线程模型验证

### M2（第 3-5 周）
- [ ] 讯飞 WebSocket API 完整集成（`VoiceController`，§6.2）
- [ ] L2 SQLite 缓存实现（`OptimizeEngine` 中 TODO 注释处）
- [ ] Room 数据库完整实现（DAO 方法补全）
- [ ] JWT Token 刷新逻辑（`AuthInterceptor`）

### M3（第 6-7 周）
- [ ] 证书固定真实 SHA256 指纹（`CertificatePinner`）
- [ ] 离线队列同步逻辑
- [ ] TalkBack ExploreByTouchHelper 实现（§11.5）
- [ ] Sentry 告警集成（`SignInputApplication`）
