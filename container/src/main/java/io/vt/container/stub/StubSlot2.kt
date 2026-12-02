package io.vt.container.stub

// 与 app/src/main/AndroidManifest.xml 中 :g2 进程的四个占位 Activity 一一对应。
// SlotConfig.MAX_SLOTS 为 4，缺失这些类会让第三个 Guest 的 startActivity 抛
// ActivityNotFoundException / 无法被 AMS 拉起。
class StubStandard2 : BaseStubActivity()
class StubSingleTop2 : BaseStubActivity()
class StubSingleTask2 : BaseStubActivity()
class StubSingleInstance2 : BaseStubActivity()
