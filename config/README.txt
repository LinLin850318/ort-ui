# ============================================================
# ORT-UI 机型配置格式说明
# ============================================================
# 纯 UTF-8 文本，ini 风格：
#   - [device] 开始一条机型记录，可重复出现
#   - key=value 字段，每行一个
#   - # 或 ; 开头的行是注释
#   - 未知字段会被忽略，坏行会跳过，不会影响其它记录
#
# 支持的字段（至少建议填写 vendor、model、os、fingerprint、image_keywords）：
#   vendor          厂商，例如 Xiaomi / OPPO / OpenHarmony（中英文都可以，匹配时忽略大小写）
#   brand           品牌，例如 小米 / 红米 / 一加 / 真我
#   series          系列，例如 小米18 / Find X10 / GT9
#   model           机型名，例如 小米18 Pro
#   codename        内部代号，例如 songyuan；未公开可写 *
#   os              系统名，例如 HyperOS / ColorOS / OpenHarmony
#   os_version      系统版本，支持通配符，例如 4.* / 17.* / 6.1
#   android_api     Android API 等级（OpenHarmony 可写 *）
#   soc             芯片平台
#   fingerprint     系统指纹，支持 * 通配符，多行可用 \n 分隔
#   image_keywords  镜像/文件名关键字，逗号分隔，例如 hyperos,miui,xiaomi
#
# 通配符规则：
#   * 匹配任意长度字符串；字段缺失或值为 * 时跳过该字段，不判失败。
#   匹配大小写不敏感，忽略首尾空格。
#
# 自定义配置：
#   1. 复制本目录任意 txt 修改，或在应用「导入」页选择自己的 txt；
#   2. 应用支持追加或覆盖用户配置，内置配置仍然可用；
#   3. 权威版本在公开仓库 ort-ui-config：
#      https://github.com/LinLin850318/ort-ui-config
#      https://gitee.com/Xie-2010/ort-ui-config
#   4. index.txt 列出所有要拉取的配置文件，新增厂商文件只需改 index.txt。
#
# 注意：本配置只用于「机型识别 / 模拟演示」，不代表应用能运行对应厂商的真实系统。
