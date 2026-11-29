package io.github.fplus.core.helper

import android.content.Context
import io.github.xpler.core.XplerLog
import java.lang.reflect.Modifier

object AutoPlayHelper {

    /**
     * 40.6.0 自动连播改由 KMP 控制。
     *
     * 原生长按面板里的开关最终调用的是一个静态工具类（混淆名如 X.0lXm）：
     * - `isEnabled(Context): boolean` 查询当前是否已开启
     * - `toggle(Context): Boolean` 切换开关（内部同时兼容 KMP 与旧 ViewModel 两条链路，
     *   并会发 EventBus 事件、弹原生提示）
     *
     * 这里直接复用同一个工具类，保证模块注入的「连播」按钮与原生开关行为一致；
     * 若该类未匹配到，再退化为直接设置 KMP 状态。
     */
    fun openAutoPlay(context: Context) {
        runCatching {
            if (enableByNativeHelper(context)) {
                return
            }

            enableByKmp(context)
        }.onFailure {
            XplerLog.e(it)
        }
    }

    private fun enableByNativeHelper(context: Context): Boolean {
        val clazz = DexkitBuilder.autoPlayHelperClazz ?: runCatching {
            // 40.6.0 known obfuscated name, used as a fallback when Dexkit misses it
            Class.forName("X.0lXm", false, context.classLoader)
        }.getOrNull() ?: return false

        val isEnabled = clazz.declaredMethods.firstOrNull {
            Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.contentEquals(arrayOf(Context::class.java)) &&
                    it.returnType == Boolean::class.javaPrimitiveType
        }
        val toggle = clazz.declaredMethods.firstOrNull {
            Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.contentEquals(arrayOf(Context::class.java)) &&
                    it.returnType == Boolean::class.javaObjectType
        }
        if (isEnabled == null || toggle == null) {
            return false
        }

        if (isEnabled.invoke(null, context) == true) {
            return true
        }

        toggle.invoke(null, context)
        return true
    }

    /**
     * 兜底：直接打开 KMP 自动连播状态。
     * 该类名未混淆，40.6.0 中稳定存在。
     */
    private fun enableByKmp(context: Context) {
        val clazz = Class.forName(
            "com.bytedance.kmp.autoplay.FeedAutoPlayKmpServiceImpl",
            false,
            context.classLoader,
        )
        val instance = clazz.declaredMethods.firstOrNull {
            Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.isEmpty() &&
                    clazz.isAssignableFrom(it.returnType)
        }?.invoke(null) ?: return

        val isEnabled = clazz.declaredMethods.firstOrNull {
            it.parameterTypes.isEmpty() &&
                    it.returnType == Boolean::class.javaPrimitiveType &&
                    it.name == "LIZJ"
        } ?: return
        if (isEnabled.invoke(instance) == true) {
            return
        }

        clazz.declaredMethods.firstOrNull {
            it.name == "LIZIZ" &&
                    it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
        }?.invoke(instance, true)
    }
}
