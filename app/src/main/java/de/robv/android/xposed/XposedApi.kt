package de.robv.android.xposed

import android.util.Log
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import top.canyie.pine.Pine
import top.canyie.pine.callback.MethodHook

/**
 * VSu 内置 Xposed API 兼容层：模块按官方 API 编译，运行时由本层承接，
 * 方法 hook 后端为 Pine（ART inline hook）。仅支持分身进程内的 Java 方法 hook，
 * 不支持系统进程、资源 hook（IXposedHookInitPackageResources 不生效）。
 */
interface IXposedHookLoadPackage {
    @Throws(Throwable::class)
    fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam)
}

interface IXposedHookZygoteInit {
    class StartupParam {
        @JvmField var modulePath: String? = null
        @JvmField var startsSystemServer: Boolean = false
    }

    @Throws(Throwable::class)
    fun initZygote(startupParam: StartupParam)
}

abstract class XC_MethodHook(@JvmField val priority: Int = PRIORITY_DEFAULT) {
    companion object {
        const val PRIORITY_HIGHEST = 10000
        const val PRIORITY_DEFAULT = 50
        const val PRIORITY_LOWEST = -10000
    }

    open fun beforeHookedMethod(param: MethodHookParam) {}
    open fun afterHookedMethod(param: MethodHookParam) {}

    class MethodHookParam {
        // 必须 @JvmField：原版 API 这三个是 public 字段，Java 模块直接
        // 读 param.args；Kotlin 普通 var 只生成 private 字段+getter，
        // 模块访问抛 IllegalAccessError，回调每次异常、hook 无效果。
        @JvmField var method: Member? = null
        @JvmField var thisObject: Any? = null
        @JvmField var args: Array<Any?> = emptyArray()
        private var result: Any? = null
        private var throwable: Throwable? = null
        private var returnEarly = false

        fun getResult(): Any? = result
        fun setResult(result: Any?) {
            this.result = result; this.throwable = null; this.returnEarly = true
        }

        fun getThrowable(): Throwable? = throwable
        fun setThrowable(throwable: Throwable?) {
            this.throwable = throwable; this.result = null; this.returnEarly = true
        }

        fun hasThrowable(): Boolean = throwable != null
        internal fun isReturnEarly() = returnEarly
        internal fun setResultInternal(r: Any?) { result = r }
        internal fun setThrowableInternal(t: Throwable?) { throwable = t }
    }

    class Unhook(private val member: Member, private val pineUnhook: MethodHook.Unhook?) {
        fun unhook() { try { pineUnhook?.unhook() } catch (_: Throwable) {} }
        fun getHookedMethod(): Member = member
    }
}

abstract class XC_MethodReplacement(priority: Int = PRIORITY_DEFAULT) : XC_MethodHook(priority) {
    @Throws(Throwable::class)
    abstract fun replaceHookedMethod(param: MethodHookParam): Any?

    override fun beforeHookedMethod(param: MethodHookParam) {
        try {
            param.setResult(replaceHookedMethod(param))
        } catch (t: Throwable) {
            param.setThrowable(t)
        }
    }

    companion object {
        @JvmField
        val DO_NOTHING: XC_MethodReplacement = object : XC_MethodReplacement() {
            override fun replaceHookedMethod(param: MethodHookParam): Any? = null
        }
    }
}

object XposedBridge {
    private const val TAG = "VSu-Xposed"

    /** 注入器设置的日志回调：模块日志与 hook 结果同步写入 VSu 日志（模块页可见）。 */
    @Volatile
    @JvmField
    var logListener: ((String) -> Unit)? = null

    @JvmField val XPOSED_BRIDGE_VERSION: Int = 82
    @JvmStatic fun getXposedVersion(): Int = 82

    @JvmStatic
    fun log(text: String) {
        Log.i(TAG, text)
        try { logListener?.invoke("XP日志: $text") } catch (_: Throwable) {}
    }

    @JvmStatic
    fun log(t: Throwable) {
        Log.e(TAG, Log.getStackTraceString(t))
        try { logListener?.invoke("XP异常: ${t.javaClass.simpleName}: ${t.message}") }
        catch (_: Throwable) {}
    }

    /** 已成功注册的 hook 总数（v0.4.2 入口诊断：模块入口调用前后对比增量）。 */
    @Volatile @JvmField var hookCount: Int = 0

    @JvmStatic
    fun hookMethod(hookMethod: Member, callback: XC_MethodHook): XC_MethodHook.Unhook {
        val paramStack = ThreadLocal<ArrayDeque<XC_MethodHook.MethodHookParam>>()
        val pineHook = object : MethodHook() {
            override fun beforeCall(frame: Pine.CallFrame) {
                val param = XC_MethodHook.MethodHookParam().apply {
                    method = hookMethod
                    thisObject = frame.thisObject
                    args = frame.args ?: emptyArray()
                }
                val stack = paramStack.get() ?: ArrayDeque<XC_MethodHook.MethodHookParam>().also { paramStack.set(it) }
                stack.addLast(param)
                val origArgCount = frame.args?.size ?: 0
                try {
                    callback.beforeHookedMethod(param)
                } catch (t: Throwable) {
                    Log.e(TAG, "beforeHookedMethod 异常", t)
                    log("before 回调异常 ${hookMethod.declaringClass.name}#${hookMethod.name}: " +
                        "${t.javaClass.simpleName}: ${t.message}")
                }
                // 参数桥接：模块在 before 里改 param.args[i] 或整体替换
                // param.args 都必须写回 Pine frame 才会应用到原方法调用。
                // 长度不一致时按原参数个数补齐/截断，避免 Pine 桥接崩溃。
                frame.args = when {
                    param.args.size == origArgCount -> param.args
                    param.args.size > origArgCount ->
                        param.args.copyOf(origArgCount)
                    else -> Array<Any?>(origArgCount) { i ->
                        param.args.getOrNull(i)
                    }
                }
                if (param.isReturnEarly()) {
                    if (param.hasThrowable()) frame.setThrowable(param.getThrowable())
                    else frame.setResult(param.getResult())
                }
            }

            override fun afterCall(frame: Pine.CallFrame) {
                val param = paramStack.get()?.removeLastOrNull()
                    ?: XC_MethodHook.MethodHookParam().apply {
                        method = hookMethod; thisObject = frame.thisObject
                        args = frame.args ?: emptyArray()
                    }
                param.setResultInternal(frame.getResult())
                param.setThrowableInternal(frame.getThrowable())
                try {
                    callback.afterHookedMethod(param)
                } catch (t: Throwable) {
                    Log.e(TAG, "afterHookedMethod 异常", t)
                    log("after 回调异常 ${hookMethod.declaringClass.name}#${hookMethod.name}: " +
                        "${t.javaClass.simpleName}: ${t.message}")
                }
                if (param.hasThrowable()) frame.setThrowable(param.getThrowable())
                else frame.setResult(param.getResult())
            }
        }
        val unhook = try {
            Pine.hook(hookMethod, pineHook).also {
                hookCount++
                log("hook 成功: ${hookMethod.declaringClass.name}#${hookMethod.name}")
            }
        } catch (t: Throwable) {
            log("hook 失败: ${hookMethod.declaringClass.name}#${hookMethod.name} " +
                "${t.javaClass.simpleName}: ${t.message}")
            throw t
        }
        return XC_MethodHook.Unhook(hookMethod, unhook)
    }

    @JvmStatic
    fun hookAllMethods(hookClass: Class<*>, methodName: String, callback: XC_MethodHook): Set<XC_MethodHook.Unhook> {
        val result = mutableSetOf<XC_MethodHook.Unhook>()
        for (m in hookClass.declaredMethods) {
            if (m.name == methodName) {
                try { result.add(hookMethod(m, callback)) } catch (t: Throwable) { log(t) }
            }
        }
        return result
    }

    @JvmStatic
    fun hookAllConstructors(hookClass: Class<*>, callback: XC_MethodHook): Set<XC_MethodHook.Unhook> {
        val result = mutableSetOf<XC_MethodHook.Unhook>()
        for (c in hookClass.declaredConstructors) {
            try { result.add(hookMethod(c, callback)) } catch (t: Throwable) { log(t) }
        }
        return result
    }

    @JvmStatic
    @Throws(IllegalAccessException::class, java.lang.reflect.InvocationTargetException::class)
    fun invokeOriginalMethod(method: Member, thisObject: Any?, args: Array<Any?>?): Any? =
        Pine.invokeOriginalMethod(method, thisObject, *(args ?: emptyArray()))
}

object XposedHelpers {
    @JvmStatic
    fun findClass(className: String, classLoader: ClassLoader?): Class<*> =
        Class.forName(className, false, classLoader ?: XposedHelpers::class.java.classLoader)

    @JvmStatic
    fun findClassIfExists(className: String, classLoader: ClassLoader?): Class<*>? =
        try { findClass(className, classLoader) } catch (_: Throwable) { null }

    @JvmStatic
    fun findMethodExact(clazz: Class<*>, methodName: String, vararg parameterTypes: Any): Method {
        val types = parameterTypes.map { toClass(it, clazz.classLoader) }.toTypedArray()
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                return c.getDeclaredMethod(methodName, *types).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                c = c.superclass
            }
        }
        throw NoSuchMethodError("$clazz#$methodName")
    }

    @JvmStatic
    fun findConstructorExact(clazz: Class<*>, vararg parameterTypes: Any): Constructor<*> {
        val types = parameterTypes.map { toClass(it, clazz.classLoader) }.toTypedArray()
        return clazz.getDeclaredConstructor(*types).apply { isAccessible = true }
    }

    private fun toClass(o: Any, loader: ClassLoader?): Class<*> = when (o) {
        is Class<*> -> o
        is String -> findClass(o, loader)
        else -> throw IllegalArgumentException("参数类型不支持: $o")
    }

    @JvmStatic
    fun findAndHookMethod(
        className: String, classLoader: ClassLoader?, methodName: String,
        vararg parameterTypesAndCallback: Any
    ): XC_MethodHook.Unhook {
        val clazz = findClass(className, classLoader)
        return findAndHookMethod(clazz, methodName, *parameterTypesAndCallback)
    }

    @JvmStatic
    fun findAndHookMethod(
        clazz: Class<*>, methodName: String,
        vararg parameterTypesAndCallback: Any
    ): XC_MethodHook.Unhook {
        require(parameterTypesAndCallback.isNotEmpty()) { "缺少 XC_MethodHook 回调" }
        val callback = parameterTypesAndCallback.last() as XC_MethodHook
        val paramTypes = parameterTypesAndCallback.dropLast(1).toTypedArray()
        val method = findMethodExact(clazz, methodName, *paramTypes)
        return XposedBridge.hookMethod(method, callback)
    }

    @JvmStatic
    fun findAndHookConstructor(
        className: String, classLoader: ClassLoader?,
        vararg parameterTypesAndCallback: Any
    ): XC_MethodHook.Unhook {
        val clazz = findClass(className, classLoader)
        val callback = parameterTypesAndCallback.last() as XC_MethodHook
        val paramTypes = parameterTypesAndCallback.dropLast(1).toTypedArray()
        return XposedBridge.hookMethod(findConstructorExact(clazz, *paramTypes), callback)
    }

    @JvmStatic
    fun findField(clazz: Class<*>, fieldName: String): Field {
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                return c.getDeclaredField(fieldName).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        throw NoSuchFieldError("$clazz#$fieldName")
    }

    @JvmStatic
    fun getObjectField(obj: Any, fieldName: String): Any? =
        findField(obj.javaClass, fieldName).get(obj)

    @JvmStatic
    fun setObjectField(obj: Any, fieldName: String, value: Any?) {
        findField(obj.javaClass, fieldName).set(obj, value)
    }

    @JvmStatic
    fun getStaticObjectField(clazz: Class<*>, fieldName: String): Any? =
        findField(clazz, fieldName).get(null)

    @JvmStatic
    fun setStaticObjectField(clazz: Class<*>, fieldName: String, value: Any?) {
        findField(clazz, fieldName).set(null, value)
    }

    @JvmStatic
    fun callMethod(obj: Any, methodName: String, vararg args: Any?): Any? {
        val types: Array<Class<*>> = args.map { (it?.javaClass ?: Any::class.java) as Class<*> }.toTypedArray()
        val m = findMethodBestMatch(obj.javaClass, methodName, types)
        return m.invoke(obj, *args)
    }

    @JvmStatic
    fun callStaticMethod(clazz: Class<*>, methodName: String, vararg args: Any?): Any? {
        val types: Array<Class<*>> = args.map { (it?.javaClass ?: Any::class.java) as Class<*> }.toTypedArray()
        val m = findMethodBestMatch(clazz, methodName, types)
        return m.invoke(null, *args)
    }

    private fun findMethodBestMatch(clazz: Class<*>, name: String, types: Array<Class<*>>): Method {
        var c: Class<*>? = clazz
        while (c != null) {
            for (m in c.declaredMethods) {
                if (m.name != name || m.parameterTypes.size != types.size) continue
                var ok = true
                for (i in types.indices) {
                    if (!wrap(m.parameterTypes[i]).isAssignableFrom(wrap(types[i]))) { ok = false; break }
                }
                if (ok) return m.apply { isAccessible = true }
            }
            c = c.superclass
        }
        throw NoSuchMethodError("$clazz#$name")
    }

    private fun wrap(c: Class<*>): Class<*> = when (c) {
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        else -> c
    }

    @JvmStatic
    fun newInstance(clazz: Class<*>, vararg args: Any?): Any {
        val types: Array<Class<*>> = args.map { (it?.javaClass ?: Any::class.java) as Class<*> }.toTypedArray()
        for (ctor in clazz.declaredConstructors) {
            if (ctor.parameterTypes.size != types.size) continue
            var ok = true
            for (i in types.indices) {
                if (!wrap(ctor.parameterTypes[i]).isAssignableFrom(wrap(types[i]))) { ok = false; break }
            }
            if (ok) return ctor.apply { isAccessible = true }.newInstance(*args)
        }
        throw NoSuchMethodError("$clazz.<init>")
    }

    @JvmStatic
    fun findMethodExact(
        className: String, classLoader: ClassLoader?, methodName: String,
        vararg parameterTypes: Any
    ): Method = findMethodExact(findClass(className, classLoader), methodName, *parameterTypes)

    @JvmStatic
    fun callMethod(
        obj: Any, methodName: String, parameterTypes: Array<Class<*>>, vararg args: Any?
    ): Any? = findMethodExact(obj.javaClass, methodName, *parameterTypes).invoke(obj, *args)

    @JvmStatic
    fun callStaticMethod(
        clazz: Class<*>, methodName: String, parameterTypes: Array<Class<*>>,
        vararg args: Any?
    ): Any? = findMethodExact(clazz, methodName, *parameterTypes).invoke(null, *args)

    @JvmStatic
    fun getIntField(obj: Any, fieldName: String): Int =
        findField(obj.javaClass, fieldName).getInt(obj)

    @JvmStatic
    fun setIntField(obj: Any, fieldName: String, value: Int) {
        findField(obj.javaClass, fieldName).setInt(obj, value)
    }

    @JvmStatic
    fun getBooleanField(obj: Any, fieldName: String): Boolean =
        findField(obj.javaClass, fieldName).getBoolean(obj)

    @JvmStatic
    fun setBooleanField(obj: Any, fieldName: String, value: Boolean) {
        findField(obj.javaClass, fieldName).setBoolean(obj, value)
    }

    @JvmStatic
    fun getLongField(obj: Any, fieldName: String): Long =
        findField(obj.javaClass, fieldName).getLong(obj)

    @JvmStatic
    fun setLongField(obj: Any, fieldName: String, value: Long) {
        findField(obj.javaClass, fieldName).setLong(obj, value)
    }

    @JvmStatic
    fun getStaticIntField(clazz: Class<*>, fieldName: String): Int =
        findField(clazz, fieldName).getInt(null)

    @JvmStatic
    fun setStaticIntField(clazz: Class<*>, fieldName: String, value: Int) {
        findField(clazz, fieldName).setInt(null, value)
    }

    @JvmStatic
    fun getStaticBooleanField(clazz: Class<*>, fieldName: String): Boolean =
        findField(clazz, fieldName).getBoolean(null)

    @JvmStatic
    fun setStaticBooleanField(clazz: Class<*>, fieldName: String, value: Boolean) {
        findField(clazz, fieldName).setBoolean(null, value)
    }
}

/** 资源 hook 桩：VSu 不支持资源 hook，接口存在避免模块类加载失败，回调不触发。 */
interface IXposedHookInitPackageResources {
    class InitPackageResourcesParam {
        @JvmField var packageName: String = ""
        @JvmField var res: android.content.res.Resources? = null
    }

    @Throws(Throwable::class)
    fun handleInitPackageResources(resparam: InitPackageResourcesParam)
}

/**
 * XSharedPreferences 兼容：读取模块 shared_prefs XML。
 * 沙盒内依次尝试：VSu 镜像目录（注入器设置 prefsBaseDir）、
 * /data/data/<pkg>/shared_prefs、/data/user/0/<pkg>/shared_prefs。
 * 读不到时返回空配置（模块用默认值），reload 可重新读取。
 */
class XSharedPreferences private constructor(
    private val prefFile: java.io.File?, @Suppress("UNUSED_PARAMETER") marker: Boolean
) : android.content.SharedPreferences {

    constructor(packageName: String, prefFileName: String) : this(
        resolvePrefFile(packageName, prefFileName), true
    )

    constructor(packageName: String) : this(packageName, packageName + "_preferences")

    constructor(file: java.io.File) : this(file, true)

    @Volatile
    private var values: Map<String, Any?> = loadValues()

    @Volatile
    private var loadedMtime: Long = prefFile?.lastModified() ?: 0L

    init {
        // 读不到配置是模块 hook 成功却无效果的头号原因，日志必须可见
        XposedBridge.log(
            "XSharedPreferences file=$prefFile exists=${prefFile?.exists()} keys=${values.size}"
        )
    }

    fun reload() {
        val mtime = prefFile?.lastModified() ?: 0L
        if (mtime != loadedMtime || values.isEmpty()) {
            values = loadValues()
            loadedMtime = mtime
            XposedBridge.log(
                "XSharedPreferences reload file=$prefFile keys=${values.size}"
            )
        }
    }
    fun makeWorldReadable(): Boolean = true
    fun getFile(): java.io.File? = prefFile

    private fun loadValues(): Map<String, Any?> {
        val f = prefFile ?: return emptyMap()
        if (!f.exists()) return emptyMap()
        return try {
            val map = mutableMapOf<String, Any?>()
            val parser = android.util.Xml.newPullParser()
            f.inputStream().use { input ->
                parser.setInput(input, "UTF-8")
                var event = parser.eventType
                while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
                        val name = parser.getAttributeValue(null, "name")
                        val value = parser.getAttributeValue(null, "value")
                        if (name != null) {
                            when (parser.name) {
                                "string" -> map[name] = parser.nextText()
                                "boolean" -> map[name] = value?.toBoolean() ?: false
                                "int" -> map[name] = value?.toIntOrNull() ?: 0
                                "long" -> map[name] = value?.toLongOrNull() ?: 0L
                                "float" -> map[name] = value?.toFloatOrNull() ?: 0f
                                "set" -> {
                                    val set = mutableSetOf<String>()
                                    var e = parser.next()
                                    while (!(e == org.xmlpull.v1.XmlPullParser.END_TAG &&
                                            parser.name == "set")
                                    ) {
                                        if (e == org.xmlpull.v1.XmlPullParser.START_TAG &&
                                            parser.name == "string"
                                        ) set.add(parser.nextText())
                                        e = parser.next()
                                    }
                                    map[name] = set
                                }
                            }
                        }
                    }
                    event = parser.next()
                }
            }
            map
        } catch (t: Throwable) {
            XposedBridge.log("XSharedPreferences 读取失败 $f: ${t.message}")
            emptyMap()
        }
    }

    override fun getAll(): Map<String, *> = values
    override fun getString(key: String, defValue: String?): String? =
        values[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
        values[key] as? Set<String> ?: defValues

    override fun getInt(key: String, defValue: Int): Int =
        (values[key] as? Number)?.toInt() ?: defValue

    override fun getLong(key: String, defValue: Long): Long =
        (values[key] as? Number)?.toLong() ?: defValue

    override fun getFloat(key: String, defValue: Float): Float =
        (values[key] as? Number)?.toFloat() ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        values[key] as? Boolean ?: defValue

    override fun contains(key: String): Boolean = values.containsKey(key)
    override fun edit(): android.content.SharedPreferences.Editor =
        throw UnsupportedOperationException("XSharedPreferences 只读")

    override fun registerOnSharedPreferenceChangeListener(
        listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
    }

    companion object {
        /** 注入器设置的模块配置镜像目录（宿主 files/vsu/xp_prefs）。 */
        @Volatile
        @JvmField
        var prefsBaseDir: java.io.File? = null

        private fun resolvePrefFile(packageName: String, prefFileName: String): java.io.File? {
            val candidates = listOfNotNull(
                prefsBaseDir?.let { java.io.File(it, "$packageName/$prefFileName.xml") },
                java.io.File("/data/data/$packageName/shared_prefs/$prefFileName.xml"),
                java.io.File("/data/user/0/$packageName/shared_prefs/$prefFileName.xml")
            )
            return candidates.firstOrNull { it.exists() } ?: candidates.firstOrNull()
        }
    }
}
