package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** WorkBuddy CN/Global AuthService check-in contract. No refresh replay or alternate claim path. */
final class WorkBuddyCheckin {
    static final String STATUS="/v2/billing/meter/checkin-activity-status", CLAIM="/v2/billing/meter/daily-checkin";
    private static final String AXIOS_UA="axios/1.16.1";
    private WorkBuddyCheckin() { }
    private static final class Reply { int http, code; JSONObject data; }
    static boolean supported(String provider) { return "workbuddy".equals(provider)||"workbuddy-ai".equals(provider); }
    static boolean eligible(String provider,JSONObject a) {
        if(!supported(provider)||a==null||!WorkBuddyAllowance.eligible(a))return false;
        String key=a.optString("access",a.optString("token","")).trim();
        if(key.isEmpty()||!safe(key))return false;
        // 国际版 5.12.5 起仅个人 OAuth 账号开放每日签到；非 OAuth 按 API Key 处理。
        if("workbuddy-ai".equals(provider)&&!"oauth".equals(a.optString("type")))return false;
        try { if(!WorkBuddyLogin.enterpriseValue(a).isEmpty())return false; }
        catch(IOException invalid){return false;}
        return true;
    }
    private static boolean safe(String value) {
        if(value==null||value.isEmpty()||value.length()>16384)return false;
        for(int i=0;i<value.length();i++)if(value.charAt(i)<32||value.charAt(i)==127)return false;
        return true;
    }
    private static Map<String,String> headers(String provider,JSONObject a) throws IOException {
        boolean ai="workbuddy-ai".equals(provider);
        String key=a.optString("access",a.optString("token","")).trim();
        if(key.isEmpty()||!safe(key))throw new IOException("sign in required");
        String uid=a.optString("uid","").trim(),domain=a.optString("domain","").trim();
        if((!uid.isEmpty()&&!safe(uid))||(!domain.isEmpty()&&!safe(domain)))throw new IOException("invalid account identity");
        String enterprise=WorkBuddyLogin.enterpriseValue(a);
        if(!enterprise.isEmpty()&&!safe(enterprise))throw new IOException("invalid enterprise identity");
        Map<String,String> out=new LinkedHashMap<>();
        out.put("Accept","application/json");
        out.put("Accept-Encoding","identity");
        out.put("Content-Type","application/json");
        out.put("X-Request-ID",UUID.randomUUID().toString().replace("-",""));
        out.put("User-Agent",AXIOS_UA);
        out.put("Authorization","Bearer "+key);
        if(!uid.isEmpty())out.put("X-User-Id",uid);
        if(!enterprise.isEmpty()){out.put("X-Enterprise-Id",enterprise);out.put("X-Tenant-Id",enterprise);}
        String targetDomain=ai?"www.workbuddy.ai":domain;
        if(!targetDomain.isEmpty())out.put("X-Domain",targetDomain);
        out.put("X-Client-Version",WorkBuddyPolicy.app(ai));
        out.put("X-Client-Platform","macos");
        out.put("X-Client-Product",ai?"workbuddy-ai":"WorkBuddy");
        String device=a.optString("deviceToken","").trim();
        if(!device.isEmpty()&&safe(device))out.put("X-Device-Token",device);
        return out;
    }
    private static Reply request(String provider,JSONObject a,String path,WorkBuddyLogin.ConnectionFactory factory) throws Exception {
        if(STATUS.equals(path))CheckinEvidence.query();
        String origin=WorkBuddyAuth.origin(provider);
        Map<String,String> headers=headers(provider,a);
        HttpURLConnection c=factory.open(origin+path);
        try {
            c.setInstanceFollowRedirects(false);c.setRequestMethod("POST");c.setConnectTimeout(5000);c.setReadTimeout(5000);
            for(Map.Entry<String,String> h:headers.entrySet())c.setRequestProperty(h.getKey(),h.getValue());
            c.setDoOutput(true);c.setFixedLengthStreamingMode(2);
            try(OutputStream o=c.getOutputStream()){if(CLAIM.equals(path))CheckinEvidence.claim();o.write(new byte[]{'{','}'});}
            Reply out=new Reply();out.http=c.getResponseCode();CheckinEvidence.reply(out.http,"");InputStream input=out.http>=200&&out.http<300?c.getInputStream():c.getErrorStream();
            if(input==null){out.code=-1;return out;}
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();long deadline=System.nanoTime()+5000000000L;
            try(InputStream in=input){byte[] b=new byte[4096];int n;while((n=in.read(b))!=-1){if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();if(bytes.size()+n>65536||System.nanoTime()>deadline)throw new IOException("checkin response bound");bytes.write(b,0,n);}}
            JSONObject json=new JSONObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8));Object code=json.opt("code");if(code instanceof Number){double n=((Number)code).doubleValue();if(!Double.isFinite(n)||n!=((Number)code).longValue()||n<0||n>Integer.MAX_VALUE)throw new IOException("invalid checkin code");}else if(!(code instanceof String)||!((String)code).matches("[0-9]{1,9}"))throw new IOException("invalid checkin code");out.code=json.optInt("code",-1);CheckinEvidence.reply(out.http,Integer.toString(out.code));out.data=json.optJSONObject("data");return out;
        } finally {c.disconnect();}
    }
    static JSONObject checkin(String provider,JSONObject a,WorkBuddyLogin.ConnectionFactory factory) {
        CheckinEvidence.prepare();
        if(!eligible(provider,a))return new JSONObject().put("outcome","ineligible").put("message","此 WorkBuddy 版本、企业账号或 API Key 不支持签到");
        Reply status;
        try {status=request(provider,a,STATUS,factory);}catch(Exception e){return CheckinEvidence.failure(e);}
        if(status.http>=200&&status.http<300&&status.code==1001)return new JSONObject().put("outcome","done").put("verified",true);
        if(status.http<200||status.http>=300||status.code!=0)return new JSONObject().put("outcome",status.http==401?"ineligible":"failed").put("safeToRetry",true).put("message","签到状态查询被上游拒绝，未发送领取请求");
        JSONObject s=status.data;if(s==null||!(s.opt("active") instanceof Boolean))return new JSONObject().put("outcome","failed").put("safeToRetry",true).put("message","签到活动状态不完整，未发送领取请求");
        if(!s.optBoolean("active"))return new JSONObject().put("outcome","inactive");
        Object checked=s.has("today_checked_in")?s.opt("today_checked_in"):s.opt("todayCheckedIn");
        if(!(checked instanceof Boolean))return new JSONObject().put("outcome","failed").put("safeToRetry",true).put("message","今日签到状态不完整，未发送领取请求");
        if(Boolean.TRUE.equals(checked)){JSONObject r=new JSONObject().put("outcome","done").put("verified",true);number(r,"credit",s.has("today_credit")?s.opt("today_credit"):s.opt("daily_credit"));return r;}
        // One mutation only. A lost answer is not permission to send the claim again.
        Reply claim;try{claim=request(provider,a,CLAIM,factory);}catch(Exception lost){return CheckinEvidence.failure(lost);}
        if(claim.http==401)return new JSONObject().put("outcome","ineligible").put("message","WorkBuddy 拒绝当前客户端领取，请在官方客户端签到");
        if(claim.http<200||claim.http>=300)return new JSONObject().put("outcome","unknown").put("message","领取未得到可确认答复，今天不重复发送");
        if(claim.code==1001)return new JSONObject().put("outcome","done").put("verified",true);
        if(claim.code==1002)return new JSONObject().put("outcome","ineligible");
        if(claim.code==1003)return new JSONObject().put("outcome","inactive");
        if(claim.code!=0)return new JSONObject().put("outcome","unknown").put("message","领取未得到成功确认，今天不重复发送");
        JSONObject result=new JSONObject().put("outcome","claimed").put("verified",true).put("evidenceType","official_claim");if(claim.data!=null){
            double credit=numberValue(claim.data.opt("credit")),daily=numberValue(claim.data.opt("daily_credit")),bonus=numberValue(claim.data.opt("bonus_credit"));
            double earned=credit;
            if(!(earned>0)&&(daily>0||bonus>0))earned=(daily>0?daily:0)+(bonus>0?bonus:0);
            if(Double.isFinite(earned)&&earned>=0)result.put("credit",earned);
            Object streak=claim.data.has("streak_days")?claim.data.opt("streak_days"):claim.data.opt("cumulative_days");number(result,"streak",streak);
            String message=claim.data.optString("message","");if(!message.isEmpty())result.put("message",message);
        }return result;
    }
    static JSONObject status(String provider,JSONObject a,WorkBuddyLogin.ConnectionFactory factory) {
        CheckinEvidence.prepare();
        if(!eligible(provider,a))return new JSONObject().put("outcome","ineligible").put("message","此版本、企业账号或凭据不支持签到");
        try {
            Reply r=request(provider,a,STATUS,factory);
            if(r.http>=200&&r.http<300&&r.code==1001)return new JSONObject().put("outcome","done").put("verified",true).put("message","今日已签到，无需重复签到");
            if(r.http<200||r.http>=300||r.code!=0)return CheckinEvidence.failure(new IOException("status refused"));
            JSONObject data=r.data;
            if(data==null||!(data.opt("active") instanceof Boolean))return new JSONObject().put("outcome","failed").put("safeToRetry",true).put("claimPossible",false).put("message","上游签到状态缺少 active 字段，未发送领取请求");
            if(!data.optBoolean("active"))return new JSONObject().put("outcome","inactive").put("verified",true).put("message","签到活动未开放");
            Object checked=data.has("today_checked_in")?data.opt("today_checked_in"):data.opt("todayCheckedIn");
            if(!(checked instanceof Boolean))return new JSONObject().put("outcome","failed").put("safeToRetry",true).put("claimPossible",false).put("message","上游没有明确的今日签到标记，未发送领取请求");
            JSONObject out=new JSONObject().put("outcome",Boolean.TRUE.equals(checked)?"done":"not_checked").put("verified",true).put("message",Boolean.TRUE.equals(checked)?"今日已签到，无需重复签到":"今日尚未签到");
            if(Boolean.TRUE.equals(checked)){number(out,"credit",data.has("today_credit")?data.opt("today_credit"):data.opt("daily_credit"));number(out,"streak",data.opt("streak_days"));}return out;
        }catch(Exception e){return CheckinEvidence.failure(e);}
    }
    private static double numberValue(Object raw){if(!(raw instanceof Number)&&!(raw instanceof String))return Double.NaN;try{double n=Double.parseDouble(raw.toString());return Double.isFinite(n)&&n>=0?n:Double.NaN;}catch(Exception ignored){return Double.NaN;}}
    private static void number(JSONObject out,String key,Object raw){if(!(raw instanceof Number)&&!(raw instanceof String))return;try{double n=Double.parseDouble(raw.toString());if(Double.isFinite(n)&&n>=0)out.put(key,n);}catch(Exception ignored){}}
}
