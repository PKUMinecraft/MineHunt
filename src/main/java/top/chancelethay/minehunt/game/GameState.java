package top.chancelethay.minehunt.game;

/** 仅由 GameManager 在主线程推进。 */
public enum GameState {
    LOBBY,
    COUNTDOWN,
    /** 冻结阵营，等待散点和开局传送。 */
    STARTING,
    RUNNING,
    ENDED,
    RESETTING,
    /** 保留故障现场，等待管理员重试。 */
    RESET_FAILED
}
