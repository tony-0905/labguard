package com.labguard.edge.command;

/** 命令下发结果：发布失败、payload 超长等都在这里体现，不向调用方抛异常。 */
public class CommandResult {

    private final boolean published;
    private final String message;
    private final CommandRecord command;

    public CommandResult(boolean published, String message, CommandRecord command) {
        this.published = published;
        this.message = message;
        this.command = command;
    }

    public boolean isPublished() {
        return published;
    }

    public String getMessage() {
        return message;
    }

    public CommandRecord getCommand() {
        return command;
    }
}
