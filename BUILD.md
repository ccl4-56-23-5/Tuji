# 途记1.5.10+22构建

使用Windows、JDK 17、Android SDK 37、Build Tools 37.0.0、NDK 28.2.13676358和CMake 3.22.1。设置JAVA_HOME及ANDROID_HOME，从仓库根目录执行PowerShell脚本build-android.ps1。使用Gradle Wrapper构建未签名Release并运行单测与Lint。签名请自行配置。

Windows需要Python 3.12和WebView2。进入sources/NefGpsTrack/1.5.10+22，运行PowerShell命令 `& .\windows\build-windows.ps1 -Python (Get-Command python).Source`。脚本安装指定依赖，核对ExifTool 13.59后生成主程序和安装器。

两端均在运行时提供CLP口令，项目无需私有口令文件。自动化测试中的固定值只用于合成夹具。
