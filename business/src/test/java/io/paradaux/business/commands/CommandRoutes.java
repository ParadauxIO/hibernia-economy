package io.paradaux.business.commands;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.paradaux.hibernia.framework.commander.annotations.Command;
import io.paradaux.hibernia.framework.commander.annotations.Permission;
import io.paradaux.hibernia.framework.commander.annotations.Route;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.bukkit.plugin.PluginDescriptionFile;

/** Test helper: every {@code @Route} method of the Business command classes, and the declared {@code plugin.yml} nodes. */
final class CommandRoutes {
    /** One routed method; {@code key} is {@code Class: route[|alias route]} and is unique. */
    record RouteMethod(String key, Class<?> type, Method method, String rootNode, String routeNode) {}

    private CommandRoutes() {}

    static List<RouteMethod> all() {
        List<RouteMethod> routes = new ArrayList<>();
        var imported = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("io.paradaux.business.commands");
        for (JavaClass javaClass : imported) {
            Class<?> type = javaClass.reflect();
            if (!type.isAnnotationPresent(Command.class)) continue;
            Permission root = type.getAnnotation(Permission.class);
            for (Method method : type.getDeclaredMethods()) {
                Route[] declared = method.getAnnotationsByType(Route.class);
                if (declared.length == 0) continue;
                Permission own = method.getAnnotation(Permission.class);
                String route =
                        java.util.Arrays.stream(declared).map(Route::value).collect(Collectors.joining("|"));
                routes.add(new RouteMethod(
                        type.getSimpleName() + ": " + route,
                        type,
                        method,
                        root == null ? null : root.value(),
                        own == null ? null : own.value()));
            }
        }
        routes.sort(Comparator.comparing(RouteMethod::key));
        return routes;
    }

    /** Parsed with Bukkit's own loader, from the processed plugin.yml on the classpath. */
    static Map<String, org.bukkit.permissions.Permission> declaredPermissions() throws Exception {
        try (InputStream in = CommandRoutes.class.getClassLoader().getResourceAsStream("plugin.yml")) {
            if (in == null) throw new IllegalStateException("plugin.yml is not on the test classpath");
            return new PluginDescriptionFile(in)
                    .getPermissions().stream()
                            .collect(Collectors.toMap(org.bukkit.permissions.Permission::getName, Function.identity()));
        }
    }
}
