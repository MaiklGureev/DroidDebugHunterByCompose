package hunter.app

import java.io.File
import java.util.jar.JarFile

/** Ask the JVM to verify application classes without opening windows or initializing the classes. */
internal fun checkApplicationBytecode(): Int {
    val source = File(AppState::class.java.protectionDomain.codeSource.location.toURI())
    val paths = if (source.isDirectory) {
        source.walkTopDown().filter { it.isFile && it.extension == "class" }
            .map { it.relativeTo(source).invariantSeparatorsPath }.toList()
    } else {
        JarFile(source).use { jar ->
            jar.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".class") }
                .map { it.name }.toList()
        }
    }
    val classes = paths.filter { !it.startsWith("META-INF/") && it != "module-info.class" }
    check(classes.isNotEmpty()) { "No application classes found in $source" }
    for (path in classes) {
        val name = path.removeSuffix(".class").replace('/', '.')
        try {
            val type = Class.forName(name, false, AppState::class.java.classLoader)
            // Resolving members also catches verification errors deferred until reflection/invocation.
            type.declaredMethods
            type.declaredConstructors
            type.declaredFields
        } catch (failure: LinkageError) {
            throw IllegalStateException("Application bytecode verification failed: $name", failure)
        }
    }
    return classes.size
}
