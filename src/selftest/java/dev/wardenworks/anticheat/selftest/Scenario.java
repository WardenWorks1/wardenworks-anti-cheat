package dev.wardenworks.anticheat.selftest;

import java.util.function.Consumer;

/** A test: builds its patch and adds bots (each bot says whether it must stay clean or which check must catch it). */
record Scenario(String name, int ticks, Consumer<Run> setup) {
}
