package com.convallyria.forcepack.velocity.command;

import com.convallyria.forcepack.api.permission.Permissions;
import com.velocitypowered.api.command.CommandSource;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.incendo.cloud.annotations.Command;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ForcePackCommandTest {

    @Test
    void helpCommandDeclaresBothAliases() throws NoSuchMethodException {
        Command command = ForcePackCommand.class
                .getMethod("onHelp", CommandSource.class)
                .getAnnotation(Command.class);

        assertEquals("vforcepack|velocityforcepack help", command.value());
    }

    @Test
    void helpShowsAdministrativeCommandsWithPermission() {
        List<String> messages = new ArrayList<>();

        new ForcePackCommand(null).onHelp(sender(true, messages));

        assertEquals(4, messages.size());
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("/vforcepack help")));
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("/vforcepack reload [send]")));
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("/vforcepack update <hash> [--url <url>] [--target <target>]")));
    }

    @Test
    void helpHidesAdministrativeCommandsWithoutPermission() {
        List<String> messages = new ArrayList<>();

        new ForcePackCommand(null).onHelp(sender(false, messages));

        assertEquals(2, messages.size());
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("/vforcepack help")));
        assertFalse(messages.stream().anyMatch(message ->
                message.contains("/vforcepack reload")));
        assertFalse(messages.stream().anyMatch(message ->
                message.contains("/vforcepack update")));
    }

    private static CommandSource sender(boolean canReload, List<String> messages) {
        return (CommandSource) Proxy.newProxyInstance(
                CommandSource.class.getClassLoader(),
                new Class<?>[]{CommandSource.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("hasPermission")) {
                        return canReload && Permissions.RELOAD.equals(args[0]);
                    }

                    if (method.getName().equals("sendMessage")) {
                        for (Object argument : args) {
                            if (argument instanceof TextComponent) {
                                messages.add(((TextComponent) argument).content());
                            } else if (argument instanceof Component) {
                                throw new AssertionError("Unexpected component type");
                            }
                        }
                        return null;
                    }

                    throw new UnsupportedOperationException(method.getName());
                }
        );
    }
}
