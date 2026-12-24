# CamWall

安卓多路监控墙（EasyNVR / RTSP / FLV），minSdk 19（安卓 4.4 盒子可用），
纯 Java、无 AndroidX、无 Gradle，手动 `build.sh` 构建。

## 构建

本地需要 JDK 17 + Android SDK（platform-28、build-tools 34.0.0），
默认在 `~/workspace/tools` 下：

```sh
./build.sh        # 产物 ../files/CamWall.apk
```

签名 keystore 是 `debug.keystore`（本地缺失时自动生成）。
**已安装的 CamWall 只接受同签名更新包，keystore 丢了/换了就只能卸载重装。**
不要把 keystore 或其 base64 提交到仓库（`.gitignore` 已排除）。

CI（GitHub Actions，`.github/workflows/build.yml`）：push 到 `main` 自动
编译签名并发布 Release（`CamWall.apk` + `update.json`）。签名从仓库
secret `KEYSTORE_BASE64` 解码（现有 keystore 的 base64），CI 里缺 secret
会直接失败，不会生成新 key。`build.sh` 通过环境变量适配 CI：
`JAVA_HOME`、`ANDROID_SDK_ROOT`、`KEYSTORE`、`KS_PASS`、`OUT_APK`。

发新版前先升版本号，两处保持一致：

- `AndroidManifest.xml` 的 `versionCode` / `versionName`
- `MainActivity.java` 的 `APP_VERSION_CODE` / `APP_VERSION_NAME`

不升版 push 只会覆盖同 tag 的 Release 资产，客户端会显示「已是最新」。

## 在线更新（3.10+）

设置页底部版本号（或「版本更新」卡片里的按钮）点击后手动检查：

```
https://github.com/a1607987315/CamWall/releases/latest/download/update.json
{"versionCode":31,"versionName":"3.10","apkUrl":"https://.../CamWall.apk","sha256":"<64位hex>"}
```

有新版才下载，显示进度（可取消）；依次校验 sha256、包名
`com.nolan.camwall`、APK 版本与 update.json 一致、签名与已安装一致，
全过才拉起系统安装器。不会开机自动检查。HTTPS 始终验证证书
（复用 `TlsCompat` 的 TLS 1.2 + 内置根证书，含 GitHub 常用根），
不受 EasyNVR「忽略证书」开关影响。连不上 GitHub 的盒子继续用
手机扫码上传 APK 更新。

## 离线测试

```sh
javac -encoding UTF-8 -d /tmp/cwtest \
  src/com/nolan/camwall/Updater.java \
  src/com/nolan/camwall/TlsCompat.java \
  test/UpdaterTest.java
java -cp /tmp/cwtest com.nolan.camwall.UpdaterTest
```
