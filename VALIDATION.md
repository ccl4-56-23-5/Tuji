# 1.5.6+18自动测试范围

Windows和Python回归通过68项，未提供真实NEF相机样片的1项跳过。合成JPG、PNG、HEIC、DNG用于ExifTool回写。共享页面在Edge模拟桥接下完成74项检查，覆盖窄屏、横屏和桌面横幅的角色可见性。CLP1测试向量在Java和Python一致。可用qa/route_benchmark.py对照合成轨迹误差。模拟结果不代表真机定位表现，仍需真机检查锁屏定位、功耗及不同相机时间偏差。
