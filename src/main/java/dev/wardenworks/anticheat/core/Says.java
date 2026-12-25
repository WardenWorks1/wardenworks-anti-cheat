package dev.wardenworks.anticheat.core;

/**
 * What Smart makes of a flag, in plain words. Every part reads fine on its own and is "" when there's nothing to say.
 *
 * @param name what it looks like, "Scaffold"
 * @param sure how sure that is, see below
 * @param did what they did, counted: "They placed 19 blocks in 3 seconds and didn't look at 18 of them."
 * @param why why a normal player doesn't do that
 * @param but what speaks against it: it only happened once, their ping jumped right then
 */
public record Says(String name, int sure, String did, String why, String but) {
	public static final int NO_IDEA = 0, MAYBE = 1, MIGHT = 2, SURE = 3;
	public static final Says NOTHING = new Says("", NO_IDEA, "", "", "");

	public boolean empty() {
		return name.isEmpty() && did.isEmpty();
	}

	/** "Pretty sure it's Scaffold." Some flags only say that something's off, those don't get a cheat's name. */
	public String head() {
		if (empty()) return "";
		boolean which = !name.isEmpty() && !Explain.VAGUE.contains(name);
		String it = Explain.called(name);
		return switch (sure) {
			case SURE -> which ? "Pretty sure it's " + it + "." : "Pretty sure it's a cheat, can't tell which.";
			case MIGHT -> which ? "Might be " + it + "." : "Might be a mod, can't tell which.";
			case MAYBE -> which ? "Maybe " + it + "." : "Not sure what this is.";
			default -> "Not sure what this is.";
		};
	}

	/** All of it on one line, for the log and the console. */
	public String text() {
		StringBuilder b = new StringBuilder();
		for (String s : new String[] {head(), but, did, why}) if (!s.isEmpty()) b.append(b.isEmpty() ? "" : " ").append(s);
		return b.toString();
	}
}
