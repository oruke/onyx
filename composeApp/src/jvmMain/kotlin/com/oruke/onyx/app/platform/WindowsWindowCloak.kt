package com.oruke.onyx.app.platform

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Color
import java.awt.Window
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFrame

/** Win32 DWM 属性：在桌面合成器中临时隐藏窗口绘制，直到首帧与最大化布局完全就绪再原子显窗。 */
private const val DWMWA_CLOAK = 13

/** Win32 DWM 属性：启用深色非客户区/标题栏边框，避免新建窗口首帧闪现浅色原生边框。 */
private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20

/** Win32 `BOOL` 参数字节宽度（4 字节 `DWORD`）。 */
private const val WIN32_BOOL_BYTE_SIZE = 4

/** Win32 `DwmSetWindowAttribute` 所需的 `dwmapi.dll` JNA 绑定。 */
private interface WindowsDwmApi : StdCallLibrary {
    /**
     * 设置指定顶层窗口的 DWM 合成属性。
     *
     * @param hwnd 目标原生窗口句柄。
     * @param dwAttribute DWM 属性编号（如 `DWMWA_CLOAK`、`DWMWA_USE_IMMERSIVE_DARK_MODE`）。
     * @param pvAttribute 属性值内存指针。
     * @param cbAttribute 属性值字节大小。
     * @return HRESULT 返回码，`0`（`S_OK`）表示成功。
     */
    @Suppress("FunctionNaming") // 必须严格匹配 Win32 dwmapi.dll 导出函数名。
    fun DwmSetWindowAttribute(
        hwnd: HWND,
        dwAttribute: Int,
        pvAttribute: Pointer,
        cbAttribute: Int,
    ): Int

    companion object {
        /** 延迟加载的 `dwmapi.dll` 实例，非 Windows 平台不会被触发。 */
        val instance: WindowsDwmApi by lazy { Native.load("dwmapi", WindowsDwmApi::class.java) }
    }
}

/**
 * 将原生 AWT/Swing 窗口底色预设为纯黑，消除 Skiko Direct3D 首帧提交前 `WM_ERASEBKGND` 擦除导致的白底闪屏。
 */
internal fun Window.applyDarkNativeSurfaceBackground() {
    background = Color.BLACK
    if (this is JFrame) {
        contentPane?.background = Color.BLACK
        rootPane?.background = Color.BLACK
    }
}

/**
 * 在 Windows 上为已具备原生句柄的窗口启用或关闭 DWM 深色边框属性。
 *
 * @param enabled 为 `true` 时启用深色模式。
 * @return DWM 调用成功返回 `true`，非 Windows、句柄未就绪或系统不支持时返回 `false`。
 */
internal fun Window.applyWindowsImmersiveDarkMode(enabled: Boolean): Boolean {
    return setWindowsDwmBooleanAttribute(DWMWA_USE_IMMERSIVE_DARK_MODE, enabled)
}

/**
 * 在 Windows DWM 合成器层面临时隐藏或恢复窗口显示（`DWMWA_CLOAK`）。
 *
 * 与修改 `isVisible` 或 `opacity` 不同，Cloak 期间原生窗口仍正常完成 `ShowWindow`、最大化布局与 Skiko Direct3D 首帧渲染，
 * 解除 Cloak 时用户直接看到完整成型的最大化深色首帧，彻底消除“浮窗跳变最大化”和“白闪黑”。
 *
 * @param cloaked 为 `true` 时在合成器中隐藏窗口，为 `false` 时立即恢复显示。
 * @return DWM 调用成功返回 `true`，非 Windows 或句柄未就绪时返回 `false`。
 */
internal fun Window.setWindowsDwmCloak(cloaked: Boolean): Boolean {
    return setWindowsDwmBooleanAttribute(DWMWA_CLOAK, cloaked)
}

/**
 * 管理单个原生窗口首次上屏期间的 Windows DWM Cloak 状态（`cloakBeforeShow` 与幂等 `uncloakOnce`）。
 *
 * @param window 目标原生桌面窗口。
 */
internal class InitialWindowCloakSession(
    /** 受管原生窗口实例。 */
    private val window: Window,
) {
    /** 标记是否已成功对当前窗口施加 DWM Cloak。 */
    private val cloaked = AtomicBoolean(false)

    /** 标记是否已解除 Cloak，保证任意路径最多执行一次且不会在解除后被迟到事件重新隐身。 */
    private val uncloaked = AtomicBoolean(false)

    /**
     * 在 `DISPLAYABILITY_CHANGED`（`ShowWindow` 上屏前）启用深色边框与 DWM 隐身。
     */
    fun cloakBeforeShow() {
        if (!uncloaked.get() && window.isDisplayable && cloaked.compareAndSet(false, true)) {
            window.applyWindowsImmersiveDarkMode(true)
            if (!window.setWindowsDwmCloak(true)) {
                cloaked.set(false)
            }
        }
    }

    /**
     * 幂等解除 DWM 隐身，让已就绪的深色最大化首帧一次性呈现在屏幕上。
     */
    fun uncloakOnce() {
        if (uncloaked.compareAndSet(false, true) && cloaked.get()) {
            window.setWindowsDwmCloak(false)
        }
    }

    /**
     * 预设纯黑原生底色并挂接 `DISPLAYABILITY_CHANGED` 监听器，返回用于注销监听与兜底解隐的清理回调。
     *
     * @return 在 `DisposableEffect.onDispose` 中执行的清理回调。
     */
    fun install(): () -> Unit {
        window.applyDarkNativeSurfaceBackground()
        val listener = HierarchyListener { event ->
            val displayabilityChanged =
                (event.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong()) != 0L
            if (displayabilityChanged && window.isDisplayable) {
                // addNotify() 刚建好 Win32 HWND 且尚未调用 ShowWindow()，此时 Cloak 可 100% 屏蔽首帧白底与浮窗。
                cloakBeforeShow()
            }
        }
        window.addHierarchyListener(listener)
        if (window.isDisplayable) cloakBeforeShow()
        return {
            window.removeHierarchyListener(listener)
            uncloakOnce()
        }
    }
}

/**
 * 向 Windows DWM 写入单个 32 位布尔型窗口属性。
 *
 * @param attribute DWM 属性常量。
 * @param value 布尔值（写入 `1` 或 `0`）。
 * @return 返回 `S_OK` 时为 `true`。
 */
private fun Window.setWindowsDwmBooleanAttribute(attribute: Int, value: Boolean): Boolean {
    if (!Platform.isWindows() || !isDisplayable) return false
    return runCatching {
        val componentPointer = Native.getComponentPointer(this) ?: return false
        val flag = IntByReference(if (value) 1 else 0)
        WindowsDwmApi.instance.DwmSetWindowAttribute(
            hwnd = HWND(componentPointer),
            dwAttribute = attribute,
            pvAttribute = flag.pointer,
            cbAttribute = WIN32_BOOL_BYTE_SIZE,
        ) == 0
    }.getOrDefault(false)
}
