# furble智能设备配对客户端

来源为[gkoh/furble](https://github.com/gkoh/furble/tree/0cac22aacc3d9ef250be40849118af78a5f39f27/lib)，版权及MIT许可见LICENSE和APK内assets/licenses/furble.txt。

保留lib/blowfish的两个源文件。SmartPairing.h和SmartPairing.cpp为lib/furble内NikonBase的Pairing和NikonSmart的SmartPairing类，移除ESP32专属依赖，开放嵌套客户端类，关闭设备日志，保留上游配对消息处理。Android侧独立处理GATT和需要用户核对配对码的系统绑定。使用途记自己生成的随机客户端身份，不读取或使用其他应用的数据。
