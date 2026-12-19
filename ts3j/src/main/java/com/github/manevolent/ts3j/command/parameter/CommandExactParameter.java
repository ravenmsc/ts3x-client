package com.github.manevolent.ts3j.command.parameter;

import com.github.manevolent.ts3j.util.Ts3String;

/** Structured payloads such as SDP must retain their final CRLF and leading whitespace. */
public final class CommandExactParameter extends CommandSingleParameter {
    public CommandExactParameter(String key, String value) { super(key, value); }

    @Override public String toString() {
        String value = getValue();
        return value == null ? "" : getName() + "=" + Ts3String.escape(value);
    }
}
