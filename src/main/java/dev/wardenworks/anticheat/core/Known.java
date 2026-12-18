package dev.wardenworks.anticheat.core;

import java.util.ArrayDeque;
import java.util.function.Predicate;

/**
 * A value the client learns from us, with lag. {@link #base} is the newest value the client surely has;
 * the pending ones are newer values it may or may not have yet, oldest first.
 */
public final class Known<T> {
	private record Entry<T>(int stamp, T value) {
	}

	private T base;
	private final ArrayDeque<Entry<T>> pending = new ArrayDeque<>(2);

	public Known(T initial) {
		base = initial;
	}

	/** We sent a new value with this stamp. */
	public void sent(T value, int stamp) {
		pending.add(new Entry<>(stamp, value));
		while (pending.size() > 32) base = pending.poll().value; // a flood of changes: keep the newest ones
	}

	/** Pongs confirmed everything up to this count. */
	public void settle(int confirmed) {
		while (!pending.isEmpty() && confirmed - pending.peek().stamp > 0) base = pending.poll().value;
	}

	/** Sets the value outright (a reset we know the client did too). */
	public void reset(T value) {
		pending.clear();
		base = value;
	}

	public T sure() {
		return base;
	}

	public T newest() {
		return pending.isEmpty() ? base : pending.peekLast().value;
	}

	public boolean settled() {
		return pending.isEmpty();
	}

	/** True if the client might have a value that passes the test. */
	public boolean maybe(Predicate<T> test) {
		if (test.test(base)) return true;
		for (Entry<T> e : pending) if (test.test(e.value)) return true;
		return false;
	}

	/** True if every value the client might have passes the test. */
	public boolean surely(Predicate<T> test) {
		if (!test.test(base)) return false;
		for (Entry<T> e : pending) if (!test.test(e.value)) return false;
		return true;
	}

	public Iterable<T> all() {
		java.util.ArrayList<T> l = new java.util.ArrayList<>(pending.size() + 1);
		l.add(base);
		for (Entry<T> e : pending) l.add(e.value);
		return l;
	}
}
