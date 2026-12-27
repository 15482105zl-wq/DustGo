# DustGo
谷歌框架助手：检测谷歌三件套（服务框架 / Play 服务 / Play 商店）装没装、版本与安卓版本匹不匹配，一步步引导直链下载安装，装完复检打勾；带连通测试和站内免费订阅入口。
- 包名 com.dustan.go，最低安卓 12。
- 安装包不打包进应用：应用读 config/packages.json 清单，分块直链下载、拼回校验 SHA-256 后走系统安装器；换包只改清单和 packages 分支，不用发新版。
- 网站：https://dustan.lovable.app
