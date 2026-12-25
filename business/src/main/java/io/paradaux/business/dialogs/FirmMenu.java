package io.paradaux.business.dialogs;

import io.paradaux.business.utils.NameValidator;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.usher.*;
import io.paradaux.hibernia.framework.usher.annotations.*;
import io.paradaux.hibernia.framework.usher.input.DialogInputSpec;
import io.paradaux.hibernia.framework.usher.input.DialogInputSpec.OptionSpec;
import io.paradaux.hibernia.framework.usher.spi.DialogHandler;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandException;

/** Usher input forms opened from the Curator dashboard. Writes use the normal command dispatcher. */
@Dialog("firm-menu")
@Slf4j
public final class FirmMenu implements DialogHandler {
    public record Choice(String id, String name, String owner, String headquarters) {}

    public static final class State {
        final List<Choice> choices;
        final Integer firmId;
        final String name;
        final String balance;
        final List<String> accounts;
        final List<String> staff;
        final AtomicBoolean submitted = new AtomicBoolean();

        public State(List<Choice> choices) {
            this.choices = List.copyOf(choices);
            firmId = null;
            name = balance = "";
            accounts = staff = List.of();
        }

        public State(int id, String name, String balance, List<String> accounts, List<String> staff) {
            choices = List.of();
            firmId = id;
            this.name = name;
            this.balance = balance;
            this.accounts = List.copyOf(accounts);
            this.staff = List.copyOf(staff);
        }
    }

    @Action("back")
    public void back(@Model State state, DialogFlow flow) {
        dispatch(state, flow, "firm menu " + state.firmId);
    }

    @Screen
    public DialogView main(DialogFlow flow) {
        return money(flow);
    }

    @Screen("money")
    public DialogView money(DialogFlow flow) {
        return form(
                        "business.menu.money",
                        flow,
                        Operation.DEPOSIT,
                        Operation.WITHDRAW,
                        Operation.PAY_PLAYER,
                        Operation.PAY_FIRM,
                        Operation.PAY_INTO)
                .input(DialogInputSpec.text("amount", Text.key("business.menu.amount"))
                        .withWidth(240))
                .input(DialogInputSpec.text("target", Text.key("business.menu.target-money"))
                        .withWidth(240))
                .input(DialogInputSpec.text("memo", Text.key("business.menu.memo"))
                        .withWidth(240))
                .body("business.menu.money-help")
                .build();
    }

    @Screen("staff")
    public DialogView staff(DialogFlow flow) {
        return form("business.menu.staff", flow, Operation.HIRE, Operation.FIRE)
                .input(DialogInputSpec.text("target", Text.key("business.menu.target-player"))
                        .withWidth(240))
                .build();
    }

    @Screen("accounts")
    public DialogView accounts(@Model State state, DialogFlow flow) {
        var view = form("business.menu.accounts", flow, Operation.CREATE_ACCOUNT, Operation.DEFAULT_ACCOUNT)
                .input(DialogInputSpec.text("target", Text.key("business.menu.target-account"))
                        .withWidth(240));
        // "Set default account" picks from the firm's own accounts rather than free text.
        var choices = state.accounts.stream()
                .map(FirmMenu::accountId)
                .filter(id -> id != null)
                .toList();
        if (!choices.isEmpty()) {
            view.input(DialogInputSpec.option(
                            "account",
                            Text.key("business.menu.default-account-choice"),
                            state.accounts.stream()
                                    .filter(line -> accountId(line) != null)
                                    .map(line -> new OptionSpec(accountId(line), Text.of(Component.text(line)), false))
                                    .toList())
                    .withWidth(240));
        }
        return view.build();
    }

    /** The account number at the start of a dashboard account line ("12 · Main ★"), or null. */
    private static String accountId(String line) {
        int end = 0;
        while (end < line.length() && Character.isDigit(line.charAt(end))) end++;
        return end == 0 || end > 9 ? null : line.substring(0, end);
    }

    private DialogView.Builder form(String title, DialogFlow flow, Operation... operations) {
        var allowed = Arrays.stream(operations)
                .filter(o -> flow.player().hasPermission(o.permission))
                .toList();
        var view = DialogView.multiAction(title)
                .columns(2)
                .button("business.menu.back", "back")
                .exit("business.menu.close");
        if (allowed.isEmpty()) return view.body("business.general.no-permission");
        return view.input(DialogInputSpec.option(
                                "operation",
                                Text.key("business.menu.action"),
                                allowed.stream()
                                        .map(o -> new OptionSpec(o.name(), Text.key(o.label), o == allowed.getFirst()))
                                        .toList())
                        .withWidth(240))
                .button("business.menu.submit", "submit");
    }

    @Action("submit")
    public void submit(
            @Input("operation") String operation,
            @Input("target") String target,
            @Input("account") String account,
            @Input("amount") String amount,
            @Input("memo") String memo,
            @Model State state,
            DialogFlow flow) {
        Operation selected;
        try {
            selected = Operation.valueOf(operation);
        } catch (RuntimeException e) {
            throw invalid();
        }
        if (!flow.player().hasPermission(selected.permission)) {
            throw new io.paradaux.hibernia.framework.exceptions.NoPermissionException("business.general.no-permission");
        }
        String command =
                selected.command(state.firmId, selected == Operation.DEFAULT_ACCOUNT ? account : target, amount);
        if (selected.money && memo != null && !memo.isBlank()) {
            if (memo.codePoints().anyMatch(Character::isISOControl)) throw invalid();
            command += " " + memo.strip();
        }
        dispatch(state, flow, command);
    }

    private static void dispatch(State state, DialogFlow flow, String command) {
        // A second click (including an old screen's callback) cannot repeat a payment or staff mutation.
        if (!state.submitted.compareAndSet(false, true)) return;
        flow.close();
        if (flow.player().isOnline() && flow.player().hasPermission("business.menu")) {
            try {
                flow.player().performCommand(command);
            } catch (CommandException e) {
                // Backstop for an argument the command parser still rejects: report it as a
                // normal invalid-input message rather than letting the exception escape.
                log.warn("A firm menu command was rejected", e);
                throw invalid();
            }
        }
    }

    private static BadCommandException invalid() {
        return new BadCommandException("business.menu.invalid");
    }

    /** What the "target" field must hold for an operation: each maps to a command argument type. */
    enum Target {
        NONE,
        /** A positive integer account number of at most 9 digits. */
        ACCOUNT_ID,
        /** A Minecraft name (optionally with a Floodgate prefix) or a UUID. */
        PLAYER,
        /** A firm id, or a firm name typed as one word. The command takes any single word. */
        FIRM,
        /** An account name typed as one word. */
        ACCOUNT_NAME;

        private static final Pattern DIGITS = Pattern.compile("[1-9][0-9]{0,8}");
        private static final Pattern PLAYER_NAME = Pattern.compile("\\.?[A-Za-z0-9_]{1,16}");
        private static final Pattern UUID_TEXT =
                Pattern.compile("[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}");

        String validate(String value) {
            boolean ok = switch (this) {
                case NONE -> true;
                case ACCOUNT_ID -> DIGITS.matcher(value).matches();
                case PLAYER ->
                    PLAYER_NAME.matcher(value).matches()
                            || UUID_TEXT.matcher(value).matches();
                case FIRM -> true;
                case ACCOUNT_NAME -> NameValidator.isValidAccountName(value);
            };
            if (!ok) throw invalid();
            return value;
        }
    }

    public enum Operation {
        DEPOSIT("deposit", "business.finance", "business.menu.deposit", true, Target.NONE),
        WITHDRAW("withdraw", "business.finance", "business.menu.withdraw", true, Target.NONE),
        PAY_PLAYER("pay player", "business.finance", "business.menu.pay-player", true, Target.PLAYER),
        PAY_FIRM("pay business", "business.finance", "business.menu.pay-firm", true, Target.FIRM),
        PAY_INTO("pay into", "business.pay", "business.menu.pay-into", true, Target.NONE),
        HIRE("hire", "business.staff.offer", "business.menu.hire", false, Target.PLAYER),
        FIRE("fire", "business.staff.fire", "business.menu.fire", false, Target.PLAYER),
        CREATE_ACCOUNT(
                "account create",
                "business.account.create",
                "business.menu.create-account",
                false,
                Target.ACCOUNT_NAME),
        DEFAULT_ACCOUNT(
                "account setdefault",
                "business.account.setdefault",
                "business.menu.default-account",
                false,
                Target.ACCOUNT_ID);
        final String route, permission, label;
        final boolean money;
        final Target target;

        Operation(String route, String permission, String label, boolean money, Target target) {
            this.route = route;
            this.permission = permission;
            this.label = label;
            this.money = money;
            this.target = target;
        }

        public String command(Integer firmId, String target, String amount) {
            if (firmId == null) throw invalid();
            // One argument per field: reject whitespace/control characters rather than allowing route injection.
            String suffix = this.target == Target.NONE ? "" : " " + this.target.validate(token(target));
            if (money) suffix += " " + token(amount);
            return "firm " + route + " " + firmId + suffix;
        }

        private static String token(String value) {
            if (value == null
                    || value.isBlank()
                    || value.length() > 100
                    || value.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c)))
                throw invalid();
            return value;
        }
    }
}
