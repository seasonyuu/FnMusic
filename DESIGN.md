# FnMusic 交互设计规范

## BottomSheet 拖动手柄

所有底部面板的顶部拖动手柄在按下、点击和拖动时均不显示 Ripple。保留手柄的触控区域、拖动手势及无障碍操作。面板内的预设、按钮等控件沿用各自的交互反馈。

使用 Material 3 的默认手柄时，在 `ModalBottomSheet` 外层通过 `LocalRippleConfiguration provides null` 关闭框架手柄的 Ripple，在面板内容入口恢复上层配置。

均衡器面板只使用「展开」和「关闭」两个状态。打开时直接展开，下拉关闭或按一次返回键即可回到播放器。
