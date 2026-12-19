package top.chancelethay.minehunt.utils;

import java.util.Objects;

/** 在加载和校验完成后，一次发布整份配置快照。 */
public final class SettingsProvider {
    private volatile Settings current;

    public SettingsProvider(Settings initial) {
        update(initial);
    }

    public Settings get() {
        return current;
    }

    public void update(Settings validated) {
        current = Objects.requireNonNull(validated, "validated");
    }
}
