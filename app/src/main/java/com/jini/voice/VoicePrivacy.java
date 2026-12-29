package com.jini.voice;
import java.util.regex.Pattern;
final class VoicePrivacy {
    private static final Pattern PRIVATE = Pattern.compile("비번|계좌|비밀|인증|토큰|도어락|자택|우리집|내주소|주민|전화번호|휴대폰번호|카드번호|비공개|패스워드|성명|신용카드|통장|결제|우편번호|password|bearer|api.?key|token|sk-|gsk_|tvly-|https?://|@|[0-9]{6}|[a-z0-9_-]{28}", Pattern.CASE_INSENSITIVE);
    static String safe(String text) {
        if(text==null)return "";
        if(PRIVATE.matcher(text.replaceAll("[\\s.()-]","")).find()||PRIVATE.matcher(text).find())return "[비공개]";
        return text;
    }
}
