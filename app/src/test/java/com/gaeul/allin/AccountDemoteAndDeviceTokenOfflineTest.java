package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Offline checks for the optional X-Device-Token header and account-level demotion hold. */
public final class AccountDemoteAndDeviceTokenOfflineTest {
    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        String token = "v3:" + "A".repeat(460);
        JSONObject account = new JSONObject().put("id", "wb-1")
                .put("access", "access-token-123456").put("uid", "u-1")
                .put("deviceToken", token);
        check(WorkBuddyPolicy.deviceToken(account).equals(token), "official v3 deviceToken accepted");
        check(WorkBuddyPolicy.deviceToken(new JSONObject().put("device_token", token)).equals(token),
                "snake_case device_token alias accepted");
        check(WorkBuddyPolicy.deviceToken(new JSONObject().put("deviceToken", "short")).isEmpty(),
                "too-short token ignored");
        check(WorkBuddyPolicy.deviceToken(new JSONObject().put("deviceToken", "v3:abc\nX")).isEmpty(),
                "control characters rejected");
        Map<String, String> cn = WorkBuddyPolicy.authServiceHeaders("workbuddy", account);
        check(token.equals(cn.get("X-Device-Token")), "CN authService injects X-Device-Token");
        Map<String, String> ai = WorkBuddyPolicy.authServiceHeaders("workbuddy-ai", account);
        check(!ai.containsKey("X-Device-Token"), "intl never carries X-Device-Token");
        check("MacOS".equals(WorkBuddyPolicy.STAINLESS_OS), "Stainless OS aligned to MacOS");
        check(WorkBuddyPolicy.CN_CHECKIN_UA.contains("Macintosh"), "CN UA matches macos platform");

        Path file = Files.createTempDirectory("account-demote-").resolve("config.json");
        GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(
                MultiAccountGatewayOfflineTest.config(new JSONArray()), file);
        try {
            Class<?> targetType = Class.forName("com.gaeul.allin.GatewayServer$RouteTarget");
            Constructor<?> ctor = targetType.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object target = ctor.newInstance();
            targetType.getDeclaredField("providerId").set(target, "workbuddy");
            targetType.getDeclaredField("account").set(target, new JSONObject().put("id", "wb-bad"));
            long now = System.currentTimeMillis();
            MultiAccountGatewayOfflineTest.invoke(gw, "demoteAccount",
                    new Class<?>[]{String.class, String.class, long.class},
                    "workbuddy", "wb-bad", now + 900000L);
            long left = (Long) MultiAccountGatewayOfflineTest.invoke(gw, "accountDemoteRemaining",
                    new Class<?>[]{targetType}, target);
            check(left > 800000L && left <= 900000L, "demotion holds the account out for ~15 min");
            MultiAccountGatewayOfflineTest.invoke(gw, "clearAccountDemote",
                    new Class<?>[]{String.class, String.class}, "workbuddy", "wb-bad");
            check((Long) MultiAccountGatewayOfflineTest.invoke(gw, "accountDemoteRemaining",
                    new Class<?>[]{targetType}, target) == 0L, "successful renewal clears demotion");
            MultiAccountGatewayOfflineTest.invoke(gw, "demoteAccount",
                    new Class<?>[]{String.class, String.class, long.class},
                    "workbuddy", "wb-bad", now - 1000L);
            check((Long) MultiAccountGatewayOfflineTest.invoke(gw, "accountDemoteRemaining",
                    new Class<?>[]{targetType}, target) == 0L, "expired demotion is removed");
            // Trae 4008 without a drained balance reading must still hold the
            // account out of the priority rotation so the next request does not hit it again.
            Class<?> attemptType = Class.forName("com.gaeul.allin.GatewayServer$Attempt");
            Constructor<?> attemptCtor = attemptType.getDeclaredConstructor();
            attemptCtor.setAccessible(true);
            Object failure = attemptCtor.newInstance();
            MultiAccountGatewayOfflineTest.invoke(gw, "traeV5Fail",
                    new Class<?>[]{attemptType, String.class, int.class, String.class, String.class},
                    failure, "trae-empty", 429, "Trae 当前账号额度不足（code 4008）", "4008");
            check(attemptType.getDeclaredField("switchAccount").getBoolean(failure),
                    "4008 falls through to the next priority account");
            targetType.getDeclaredField("providerId").set(target, "trae-cn");
            targetType.getDeclaredField("account").set(target, new JSONObject().put("id", "trae-empty"));
            long creditLeft = (Long) MultiAccountGatewayOfflineTest.invoke(gw, "accountDemoteRemaining",
                    new Class<?>[]{targetType}, target);
            check(creditLeft > 1700000L && creditLeft <= 1800000L,
                    "Trae 4008 demotes the account across requests for ~30 min");
            Object generic = attemptCtor.newInstance();
            MultiAccountGatewayOfflineTest.invoke(gw, "traeV5Fail",
                    new Class<?>[]{attemptType, String.class, int.class, String.class, String.class},
                    generic, "trae-empty", 429, "Trae v5 通用失败（code 5900000）", "5900000");
            check(attemptType.getDeclaredField("switchAccount").getBoolean(generic),
                    "5900000 still falls through to the next priority account");
            targetType.getDeclaredField("account").set(target, new JSONObject().put("id", "trae-generic"));
            check((Long) MultiAccountGatewayOfflineTest.invoke(gw, "accountDemoteRemaining",
                    new Class<?>[]{targetType}, target) == 0L,
                    "5900000 is a generic v5 failure and never demotes the whole pool");
        } finally {
            gw.stop();
        }
    }
}
