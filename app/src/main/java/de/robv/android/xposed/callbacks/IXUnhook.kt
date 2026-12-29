package de.robv.android.xposed.callbacks

interface IXUnhook<T> {
    fun unhook()
    fun getCallback(): T
}
