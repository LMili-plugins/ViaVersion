# ViaVersion LMili 适配版

本仓库是 [ViaVersion](https://github.com/ViaVersion/ViaVersion) 的 LMili 适配分支，
在上游代码基础上做最小改动，使 ViaVersion 能作为通用插件在 LMili 上运行，
并把自己的异步/延迟任务交给 LMili 的统一调度器，而不是自建线程池。

## 上游与许可证

- 上游项目：ViaVersion（https://github.com/ViaVersion/ViaVersion），
  允许新版本客户端连接旧版本 Minecraft 服务器。
- 许可证：GNU General Public License v3.0（GPL-3.0），与上游一致，
  全文见仓库根目录 `LICENSE`。本适配版的全部改动同样以 GPL-3.0 发布。
- 本仓库不是 ViaVersion 官方发布，问题请先确认是适配层问题还是上游问题；
  上游问题请到上游仓库反馈。

## 适配改动

1. **任务调度委托 LMili 统一调度器**
   （`common/src/main/java/com/viaversion/viaversion/scheduler/TaskScheduler.java`）
   - 通过反射调用 lmili-api（26.2-R0.3）的入口
     `fun.bm.mili.api.Mili.isSupported()` / `Mili.scheduler()`，
     再调用调度器的 `runAsync(Runnable)` 与
     `runDelayed(Runnable, long, TimeUnit)`；不引入对 lmili-api 的编译期依赖，
     同一个 jar 仍可在非 LMili 平台运行。
   - 每次提交任务前先查 `isSupported()`：不支持时 `Mili.scheduler()`
     返回的是静默丢弃任务的 no-op 调度器，必须避开。
   - 在 LMili 上不创建任何自有线程池（包括 scheduled 线程池）：
     回退用的上游线程池改为懒创建，只有在非 LMili 平台真正需要时才建。
   - lmili-api 没有周期任务原语，`scheduleRepeating` 用 `runDelayed`
     自我链式重排实现，近似上游 `scheduleAtFixedRate` 的固定频率语义；
     任务抛异常时停止后续周期，与上游一致。
   - 非 LMili 平台（Paper/Folia/Velocity 等）行为与上游完全一致：
     cached 线程池 + 单线程 scheduled 线程池，线程名不变。
2. **LMili 插件描述**（`bukkit/src/main/resources/lmili.json`）
   - `id` 为 `viaversion.viaversion`，声明
     `mainClass: com.viaversion.viaversion.ViaVersionPlugin`
     （通用插件必须声明主类，供 LMili 检查），
     `schedulerDelegation: LMILI_REQUIRED`。
3. **Bukkit 插件描述**（`bukkit/src/main/resources/plugin.yml`）
   - 在上游已有的 `folia-supported: true` 之外补 `mili-supported: true`。
4. **CI**（`.github/workflows/build-release.yml`）
   - `workflow_dispatch` 手动触发或推送 `v*` tag 时，用 JDK 25 构建
     universal 插件 jar 并上传 artifact；tag 触发时同时发布 GitHub Release。

## 限制（重要）

- **本源码适配版尚未在 LMili 上实机验证。** 此前在 LMili 上压测跑通的是
  官方 ViaVersion jar 手工塞入 `lmili.json` 的 repack 版，不是本仓库
  从源码构建的 jar。首次使用请在测试服验证加载、协议转换与任务调度，
  不要直接上生产服。
- 取消是协作式的：lmili-api 的 `runAsync`/`runDelayed` 不返回可取消句柄，
  `Task.cancel()` 只能置标志位，延迟任务到期时会被跳过，但 LMili 内部的
  延迟条目仍保留到到期；已开始执行的任务不会被中断。
- 只有 common 模块的 `TaskScheduler`（ViaVersion 内部异步/延迟/周期任务）
  委托给了 LMili 统一调度器。Bukkit 平台层直接调用的 Bukkit/Folia 调度器
  API（如 `runTaskAsynchronously`、实体调度器）未改动，依赖 LMili 的
  Folia 兼容层处理。
- `lmili.json` 里的 `version` 是静态字段（当前 `5.13.2`），构建时不会
  自动同步 `gradle.properties` 的 `projectVersion`，发版时需手动核对。
- 字节码目标仍为上游的 Java 17（build-logic toolchain），构建本身用
  JDK 25 运行 Gradle，toolchain 会自动下载/使用 JDK 17 编译。

## 构建

需要 JDK 25（Gradle 运行环境），并用 `bash` 调用 `gradlew`
（部分环境下执行位会丢失）：

```bash
export JAVA_HOME=/path/to/jdk-25
bash gradlew --no-daemon :viaversion:shadowJar -x test
```

产物为 universal 插件 jar（同时包含 Bukkit/Paper/Folia 与 Velocity 描述，
LMili 使用其中的 `plugin.yml` + `lmili.json`）：

```
build/libs/ViaVersion-<projectVersion>.jar
```

注意不要用 `:viaversion-bukkit:shadowJar` 的产物当最终插件 jar：
bukkit 模块对 common 只是 `compileOnlyApi`，那个 jar 不含 common/api 类。
