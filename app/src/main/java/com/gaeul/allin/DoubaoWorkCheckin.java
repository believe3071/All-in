package com.gaeul.allin;

import android.content.Context;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.IOException;

/**
 * 豆包工作（www.doubao.com 电脑版/工作版）每日签到：查询走活动详情接口，领取走隐藏 WebView 活动页点击
 * （landing/checkin 需要活动页 SDK 生成的 biz_params，纯 HTTP 会回 710010702 / 「领取结果确认中」）。
 * 领取后必须回读活动详情 daily_checkin.checked_in_today=true 才算确认到账。
 */
final class DoubaoWorkCheckin {
    static final String V3_GROUP = "pc_incentive_task_mvp_v3";
    static final String DETAIL_V3 = "/alice/ug/campaign/v3/detail/";
    static final String DETAIL_LIST = "/alice/ug/campaign/list/";

    private DoubaoWorkCheckin() { }

    static final class Daily {
        boolean checked;
        long points;
        int streak;
        int taskStatus;
        String code = "";
        String group = "";
    }

    /** 只读状态：活动详情里是否有 daily_checkin 任务、今天签没签。 */
    static JSONObject status(JSONObject account, DoubaoWorkAuth.ConnectionFactory factory, String baseUrlOverride, RequestContext req) throws Exception {
        JSONObject detail;
        try {
            detail = detail(account, factory, baseUrlOverride, req);
        } catch (DoubaoWorkAuth.Failure failure) {
            if (failure.signInExpired) return authRequired();
            throw failure;
        }
        Daily daily = parseDaily(detail);
        if (daily == null) return inactive();
        if (daily.checked) return result(daily, "done", "今日已领取豆包工作签到奖励");
        return new JSONObject().put("outcome", "not_checked").put("verified", true).put("claimable", true)
                .put("credit", daily.points).put("streak", daily.streak)
                .put("evidenceType", "official_daily_checkin")
                .put("message", "今日尚未领取豆包工作签到奖励" + pointsText(daily.points));
    }

    /** 领取：先读状态；未签则用隐藏 WebView 打开活动页点「每日签到」，再回读详情确认。 */
    static JSONObject claim(JSONObject account, Context context, DoubaoWorkAuth.ConnectionFactory factory, String baseUrlOverride, RequestContext req) throws Exception {
        JSONObject detail;
        try {
            detail = detail(account, factory, baseUrlOverride, req);
        } catch (DoubaoWorkAuth.Failure failure) {
            if (failure.signInExpired) return authRequired();
            throw failure;
        }
        Daily daily = parseDaily(detail);
        if (daily == null) return inactive();
        if (daily.checked) return result(daily, "done", "今日已领取豆包工作签到奖励");
        if (context == null) return retryable("缺少运行上下文，无法打开活动页");
        JSONObject page;
        try {
            page = DoubaoWorkClaim.claim(context, account);
        } catch (Throwable error) {
            page = DoubaoWorkClaim.failure("页面签到组件出错：" + error.getClass().getSimpleName());
        }
        String outcome = page.optString("outcome", "failed");
        String code = page.optString("code", "");
        if ("login_required".equals(code)) return authRequired();
        String pageMessage = page.optString("message", "");
        if ("claimed".equals(outcome) || "done".equals(outcome)) {
            Daily after = pollChecked(account, factory, baseUrlOverride, req);
            if (after != null && after.checked) {
                return result(after, "claimed".equals(outcome) ? "claimed" : "done",
                        "claimed".equals(outcome) ? "豆包工作签到成功" : "今日已领取豆包工作签到奖励");
            }
            return retryable((pageMessage.isEmpty() ? "页面已点击签到" : pageMessage) + "；官方状态尚未确认到账，稍后重试");
        }
        JSONObject failed = retryable(pageMessage.isEmpty() ? "页面签到未成功" : pageMessage);
        // 网页登录会话被官方拒绝(710010702)：停止后台/自动重复提交，保护当天奖励额度；
        // 用户在官方电脑版客户端手动领取后可通过只读状态查询恢复状态。
        if ("official_rejected".equals(code)) failed.put("retryBlocked", true);
        return failed;
    }

    static JSONObject inactive() {
        return new JSONObject().put("outcome", "inactive").put("verified", true).put("claimPossible", false)
                .put("message", "当前豆包工作活动未提供每日签到任务");
    }

    static JSONObject authRequired() {
        return new JSONObject().put("outcome", "auth_required").put("verified", false).put("claimPossible", false)
                .put("message", "豆包工作登录态已失效，请重新登录后再试");
    }

    static JSONObject retryable(String message) {
        return new JSONObject().put("outcome", "failed").put("safeToRetry", true).put("claimPossible", true)
                .put("reasonCode", "doubao_daily_checkin_failed")
                .put("message", "自动签到未成功：" + (message == null ? "" : message));
    }

    private static String pointsText(long points) {
        return points > 0 ? "（" + points + " 额度）" : "";
    }

    private static JSONObject result(Daily daily, String outcome, String message) {
        JSONObject out = new JSONObject().put("outcome", outcome).put("verified", true)
                .put("evidenceType", "official_daily_checkin")
                .put("message", message + pointsText(daily.points));
        if (daily.points > 0) out.put("credit", daily.points);
        if (daily.streak > 0) out.put("streak", daily.streak);
        return out;
    }

    /** 回读活动详情：0s、2s、4s 三次，只要某次 checked_in_today=true 即确认。 */
    private static Daily pollChecked(JSONObject account, DoubaoWorkAuth.ConnectionFactory factory, String baseUrlOverride, RequestContext req) {
        Daily fallback = null;
        long[] waits = {0L, 2000L, 4000L};
        for (long wait : waits) {
            if (wait > 0) {
                try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return fallback; }
            }
            try {
                Daily daily = parseDaily(detail(account, factory, baseUrlOverride, req));
                if (daily == null) continue;
                fallback = daily;
                if (daily.checked) return daily;
            } catch (DoubaoWorkAuth.Failure failure) {
                if (failure.signInExpired) return fallback;
            } catch (Exception ignored) { }
        }
        return fallback;
    }

    private static JSONObject detail(JSONObject account, DoubaoWorkAuth.ConnectionFactory factory, String baseUrlOverride, RequestContext req) throws Exception {
        String group = account == null ? "" : account.optString("campaignGroup", "").trim();
        if (group.isEmpty()) group = V3_GROUP;
        String path = V3_GROUP.equals(group) ? DETAIL_V3 : DETAIL_LIST;
        JSONObject data = DoubaoWorkAuth.apiJson(account, path,
                new JSONObject().put("campaign_group_code", group), null, factory, baseUrlOverride, req);
        String campaign = data == null ? "" : data.optString("campaign_code", "").trim();
        if (V3_GROUP.equals(group) && !campaign.isEmpty() && !campaign.equals(group))
            throw new IOException("豆包工作返回了不匹配的活动组");
        return data;
    }

    /** 递归找带 daily_checkin 布尔标记的任务行（daily_checkin.checked_in_today 为 boolean 才是每日签到）。 */
    static Daily parseDaily(JSONObject detail) {
        if (detail == null) return null;
        JSONObject data = detail.optJSONObject("data");
        return walk(data != null ? data : detail, "", 0);
    }

    private static Daily walk(JSONObject node, String inheritedGroup, int depth) {
        if (node == null || depth > 8) return null;
        String current = firstNonEmpty(node.optString("campaign_group_code", ""), node.optString("campaign_code", ""), inheritedGroup);
        for (String key : new String[]{"tasks", "campaigns", "milestones"}) {
            JSONArray rows = node.optJSONArray(key);
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                JSONObject dailyCheckin = row.optJSONObject("daily_checkin");
                if (dailyCheckin == null || !(dailyCheckin.opt("checked_in_today") instanceof Boolean)) continue;
                Daily daily = new Daily();
                daily.checked = dailyCheckin.optBoolean("checked_in_today", false);
                daily.streak = dailyCheckin.optInt("continuous_days", 0);
                JSONObject reward = dailyCheckin.optJSONObject("reward");
                if (reward != null) {
                    double amount = reward.optDouble("reward_amount", 0);
                    if (Double.isFinite(amount) && amount >= 0 && amount < 1e12) daily.points = (long) amount;
                }
                daily.taskStatus = row.optInt("task_status", 0);
                daily.code = firstNonEmpty(row.optString("campaign_code", ""), row.optString("task_code", ""), row.optString("code", ""));
                daily.group = firstNonEmpty(row.optString("campaign_group_code", ""), current, V3_GROUP);
                return daily;
            }
        }
        JSONObject child = node.optJSONObject("campaign_group");
        if (child != null) {
            Daily found = walk(child, current, depth + 1);
            if (found != null) return found;
        }
        JSONArray children = node.optJSONArray("campaign_groups");
        for (int i = 0; children != null && i < children.length(); i++) {
            JSONObject item = children.optJSONObject(i);
            if (item == null) continue;
            Daily found = walk(item, current, depth + 1);
            if (found != null) return found;
        }
        JSONObject newUserReward = node.optJSONObject("new_user_reward");
        if (newUserReward != null) {
            JSONObject dailyCheckin = newUserReward.optJSONObject("daily_checkin");
            if (dailyCheckin != null && dailyCheckin.opt("checked_in_today") instanceof Boolean) {
                Daily daily = new Daily();
                daily.checked = dailyCheckin.optBoolean("checked_in_today", false);
                daily.streak = dailyCheckin.optInt("continuous_days", 0);
                JSONObject reward = dailyCheckin.optJSONObject("reward");
                if (reward != null) {
                    double amount = reward.optDouble("reward_amount", 0);
                    if (Double.isFinite(amount) && amount >= 0 && amount < 1e12) daily.points = (long) amount;
                }
                daily.code = firstNonEmpty(newUserReward.optString("campaign_code", ""), newUserReward.optString("task_code", ""));
                daily.group = firstNonEmpty(newUserReward.optString("campaign_group_code", ""), current, V3_GROUP);
                return daily;
            }
        }
        return null;
    }

    private static String firstNonEmpty(String... values) {
        if (values == null) return "";
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return "";
    }
}
