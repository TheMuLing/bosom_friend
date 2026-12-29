package dev.bosomfriend.tools

import java.lang.reflect.Modifier

fun main() {
    val cls = try {
        Class.forName("net.minecraft.commands.arguments.selector.EntitySelectorParser")
    } catch (t: Throwable) {
        println("load failed: $t"); return
    }
    println("== public methods (runtime, mapped names) ==")
    cls.declaredMethods
        .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }
        .sortedBy { it.name }
        .forEach { m ->
            println("  " + m.returnType.simpleName + " " + m.name + "(" +
                    m.parameterTypes.joinToString(", ") { it.simpleName } + ")")
        }
    println()
    println("== public fields ==")
    cls.declaredFields.filter { Modifier.isPublic(it.modifiers) }
        .forEach { println("  " + it.type.simpleName + " " + it.name) }
}
