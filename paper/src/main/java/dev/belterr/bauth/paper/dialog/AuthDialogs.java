package dev.belterr.bauth.paper.dialog;

import dev.belterr.bauth.paper.config.Messages;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.DialogBase.DialogAfterAction;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;

/**
 * bAuth dialogs.
 *
 * <p>Each one has a single button with a custom action and no items in the body. Geyser
 * converts dialogs with fields into Bedrock forms and, if there are several buttons, turns them
 * into a dropdown list. The only exception is the login dialog of an account that can be
 * recovered, which adds "Forgot password?".
 */
public final class AuthDialogs {

    public static final Key LOGIN = Key.key("bauth", "login");
    public static final Key REGISTER = Key.key("bauth", "register");
    public static final Key CHANGE_PASSWORD = Key.key("bauth", "change_password");
    public static final Key CODE = Key.key("bauth", "code");
    /** "Forgot password?" on the login dialog. */
    public static final Key FORGOT = Key.key("bauth", "forgot");
    public static final Key RECOVER = Key.key("bauth", "recover");
    public static final Key CONFIRM_PASSWORD = Key.key("bauth", "confirm_password");

    public static final String PASSWORD = "password";
    public static final String CONFIRM = "confirm";
    public static final String CURRENT = "current";
    public static final String CODE_FIELD = "code";

    private final Messages messages;
    private final int maxPasswordLength;

    public AuthDialogs(Messages messages, int maxPasswordLength) {
        this.messages = messages;
        this.maxPasswordLength = maxPasswordLength;
    }

    /**
     * @param error message from the previous attempt, or {@code null}
     * @param bedrock whether the player is on Bedrock (see {@link #build})
     */
    public Dialog login(Component error, boolean bedrock) {
        return login(error, bedrock, false);
    }

    /** @param canRecover adds a "Forgot password?" button */
    public Dialog login(Component error, boolean bedrock, boolean canRecover) {
        List<ActionButton> buttons = new ArrayList<>();
        buttons.add(button("dialog.login-button", LOGIN));
        if (canRecover) {
            buttons.add(button("dialog.forgot-button", FORGOT));
        }
        return build("login", error, buttons, false, bedrock, List.of(input(PASSWORD, "dialog.password-label")));
    }

    /**
     * After "Forgot password?": the code that was sent and the new password twice.
     *
     * @param channel {@code "email"} or {@code "discord"}: where the code went
     */
    public Dialog recover(Component error, boolean bedrock, String channel) {
        return build("recover", messages.get("dialog.recover-body-" + channel), error,
                List.of(button("dialog.recover-button", RECOVER)), false, bedrock, List.of(
                        DialogInput.text(CODE_FIELD, messages.get("dialog.code-label")).maxLength(16).build(),
                        input(PASSWORD, "dialog.new-label"),
                        input(CONFIRM, "dialog.confirm-label")));
    }

    /** In game: confirms the password before a change that needs it. */
    public Dialog confirmPassword(Component reason, Component error) {
        return build("confirm-password", reason, error, List.of(button("dialog.confirm-password-button", CONFIRM_PASSWORD)),
                true, false, List.of(input(PASSWORD, "dialog.password-label")));
    }

    public Dialog register(Component error, boolean bedrock) {
        return build("register", error, REGISTER, false, bedrock, List.of(
                input(PASSWORD, "dialog.password-label"),
                input(CONFIRM, "dialog.confirm-label")));
    }

    /**
     * The second factor's code, after a right password or a login without one.
     *
     * @param channel {@code "totp"}, {@code "email"} or {@code "discord"}
     */
    public Dialog code(Component error, boolean bedrock, String channel) {
        return build("code", messages.get("dialog.code-body-" + channel), error, List.of(button("dialog.code-button", CODE)),
                false, bedrock, List.of(DialogInput.text(CODE_FIELD, messages.get("dialog.code-label")).maxLength(16).build()));
    }

    public Dialog changePassword(Component error) {
        return build("change", error, CHANGE_PASSWORD, true, false, List.of(
                input(CURRENT, "dialog.current-label"),
                input(PASSWORD, "dialog.new-label"),
                input(CONFIRM, "dialog.confirm-label")));
    }

    /** Text of a response field; empty string if it is missing. */
    public static String text(DialogResponseView response, String key) {
        if (response == null) {
            return "";
        }
        String value = response.getText(key);
        return value == null ? "" : value;
    }

    /**
     * @param inGame in game the dialog can be closed with Escape; before entering the world it cannot,
     *     and the client waits for the server's response after pressing the button
     * @param bedrock Geyser turns the wait into a "waiting for server" form that sometimes does not
     *     close on entering the world; for Bedrock the dialog closes when the button is pressed
     */
    private Dialog build(
            String name, Component error, Key action, boolean inGame, boolean bedrock, List<DialogInput> inputs) {
        return build(name, error, List.of(button("dialog." + name + "-button", action)), inGame, bedrock, inputs);
    }

    private Dialog build(String name, Component error, List<ActionButton> buttons, boolean inGame, boolean bedrock,
            List<DialogInput> inputs) {
        return build(name, messages.get("dialog." + name + "-body"), error, buttons, inGame, bedrock, inputs);
    }

    private ActionButton button(String labelKey, Key action) {
        return ActionButton.builder(messages.get(labelKey))
                .action(DialogAction.customClick(action, null))
                .build();
    }

    private Dialog build(String name, Component text, Component error, List<ActionButton> buttons, boolean inGame,
            boolean bedrock, List<DialogInput> inputs) {
        List<DialogBody> body = new ArrayList<>();
        body.add(DialogBody.plainMessage(text));
        if (error != null) {
            body.add(DialogBody.plainMessage(error));
        }
        DialogBase base = DialogBase.builder(messages.get("dialog." + name + "-title"))
                .canCloseWithEscape(inGame)
                .afterAction(inGame || bedrock ? DialogAfterAction.CLOSE : DialogAfterAction.WAIT_FOR_RESPONSE)
                .body(body)
                .inputs(inputs)
                .build();
        DialogType type = buttons.size() == 1
                ? DialogType.notice(buttons.get(0))
                : DialogType.multiAction(buttons).columns(1).build();
        return Dialog.create(factory -> factory.empty().base(base).type(type));
    }

    private DialogInput input(String key, String labelKey) {
        return DialogInput.text(key, messages.get(labelKey))
                .maxLength(maxPasswordLength)
                .build();
    }
}
