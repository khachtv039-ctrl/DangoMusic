// 核心：事件、模块、设置、网易云接口、播放器、一起听歌。不碰任何绘图。
dependencies {
    "implementation"("org.jcraft:jorbis:0.0.17")     // Ogg Vorbis 解码
    "implementation"("org.jcodec:jcodec:0.2.5") // AAC 解码 (JAAD)
    "implementation"("io.github.jaredmdobson:concentus:1.0.2") // WebM Opus 解码
    "implementation"("javazoom:jlayer:1.0.1")       // MP3 解码
    "implementation"("com.google.zxing:core:3.3.3") // 登录二维码
}
