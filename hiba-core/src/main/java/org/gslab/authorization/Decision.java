package org.gslab.authorization;

import java.util.List;

/**
 * Validator 審核一個任務的結論（任務安全閘門，docs/VALIDATOR_DESIGN.md）。
 *
 * <ul>
 * <li>{@code PASS}：這項檢查沒有問題（{@code reason} 可附說明，例如 log 模式下記錄的問題）</li>
 * <li>{@code REJECT}：不簽，附理由</li>
 * <li>{@code REVIEW}：要人工核准才簽（第 2d 階段；目前沒有檢查會回傳）</li>
 * </ul>
 */
public record Decision(Outcome outcome, String check, String reason) {

    public enum Outcome { PASS, REJECT, REVIEW }

    public static Decision pass(String check) {
        return new Decision(Outcome.PASS, check, "");
    }

    public static Decision pass(String check, String note) {
        return new Decision(Outcome.PASS, check, note == null ? "" : note);
    }

    public static Decision reject(String check, String reason) {
        return new Decision(Outcome.REJECT, check, reason);
    }

    public static Decision review(String check, String reason) {
        return new Decision(Outcome.REVIEW, check, reason);
    }

    public boolean passed() {
        return outcome == Outcome.PASS;
    }

    /**
     * 合併多項檢查：任一 REJECT → REJECT（第一個）；否則任一 REVIEW → REVIEW（第一個）；否則 PASS（說明串起來）。
     */
    public static Decision combine(List<Decision> decisions) {
        Decision review = null;
        StringBuilder notes = new StringBuilder();
        for (Decision d : decisions) {
            if (d.outcome == Outcome.REJECT) {
                return d;
            }
            if (d.outcome == Outcome.REVIEW && review == null) {
                review = d;
            }
            if (d.outcome == Outcome.PASS && !d.reason.isEmpty()) {
                notes.append(notes.length() == 0 ? "" : "; ").append(d.reason);
            }
        }
        return review != null ? review : pass("all", notes.toString());
    }
}
