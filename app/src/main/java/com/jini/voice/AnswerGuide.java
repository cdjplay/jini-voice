package com.jini.voice;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Format a single server reply locally. Never send a second AI request. */
public final class AnswerGuide {
    private AnswerGuide() {}
    private static boolean has(String s,String regex) {
        return Pattern.compile(regex).matcher(s).find();
    }
    private static boolean budget(String s) {
        return has(s,"여행|숙박|숙소|방값|호텔|항공|비행기|갈\\s*건데|다녀올|[0-9]박|치앙마이")
            && has(s,"예산|비용|경비|식비|얼마|방값|숙박비|밥값|견적")
            && !has(s,"켜줘|꺼줘|도어락|에어컨|조명|보일러|전등");
    }
    public static String question(String s) {
        if (budget(s) && has(s,"식비|밥\\s*먹|밥값|식사") && !has(s,"할인|프로모션|특가|쿠폰|항공|반값에|반값으로|반값짜리"))
            return s.replaceFirst("예상\\s*반값(?=이랑|과|하고|및|\\s|,)", "예상 방값");
        return s;
    }
    private static int[] stay(String s) {
        if(!budget(s) || !has(s,"방값|숙박비|숙소비|숙소\\s*비용") ||
           !has(s,"식비|밥\\s*먹|밥값|식사") ||
           has(s,"인원|명|둘|커플|가족|부부|일행|아이|어른|친구|항공|교통|비행기|총경비|관광|투어|렌트|추천|일정|마사지|할인|환율|[0-9]+\\s*인|[0-9]+\\s*끼|달러|바트|만원|만 원|비교|쇼핑|자세히|공항|여럿")) return null;
        Matcher m=Pattern.compile("([0-9]{1,2})\\s*박\\s*([0-9]{1,2})\\s*일").matcher(s);
        if(m.find()){
            int n=Integer.parseInt(m.group(1)),d=Integer.parseInt(m.group(2));
            if(n>0 && d==n+1) return new int[]{n,d};
        }
        if(has(s,"일주일|한\\s*주일|7일\\s*동안") && !s.contains("박")) return new int[]{6,7};
        return null;
    }
    // v3.6.5-clean-prompt: 앱은 사용자의 질문 문자열에 어떤 말투·형식 지시문도 덧붙이지 않는다.
    // 실사고(2026-12-31 11:08:26 · 11:10:29 · 11:11:04 · 11:11:22): STYLE("핵심 답부터 친근한 해요체로 1~2문장만…")이
    // [검색 요청] · [진단 STT] · [보정 질문] 에 그대로 섞여 들어가 8096 서버의 system 지시를 덮어썼다.
    // 말투·문장 수·표/링크 제외 규칙은 8096 HOTFIX8.2/8.3 system 지시가 담당하므로 질문 원문만 보낸다.
    public static String mediaRequest(String s) {
        return s;
    }
    public static String request(String raw) {
        return question(raw);
    }
    private static long unit(String text,String key) {
        Matcher m=Pattern.compile(key+"\\s*[:=]?\\s*([0-9]{1,9}|[0-9]{1,3}(?:,[0-9]{3}){1,2})\\s*원").matcher(text);
        if(!m.find()) return -1;
        long n=Long.parseLong(m.group(1).replace(",",""));
        return m.find() ? -1 : n;
    }
    private static String money(long n){
        long part=n%10000;
        String lead=n>=10000 ? n/10000+"만" : "";
        return part==0 ? lead+" 원" : lead+(lead.isEmpty()?"":" ")+String.format(Locale.KOREA,"%,d",part)+"원";
    }
    private static String range(long a,long b) {
        return a==b ? money(a) : money(a)+" ~ "+money(b);
    }
    private static String spokenRange(long a,long b){
        return a==b ? money(a) : money(a)+"에서 "+money(b)+" 사이";
    }
    public static String[] answer(String raw,String reply) {
        String q=question(raw), text=reply.trim();
        if(text.isEmpty()) return new String[]{reply,"답변은 지니 화면에서 확인해 주세요."};
        int[] span=stay(q);
        if(span!=null && q.length()<=500) {
            long a=unit(text,"숙박\\s*하한"),b=unit(text,"숙박\\s*상한"),
                 c=unit(text,"식비\\s*하한"),d=unit(text,"식비\\s*상한");
            if(a>0 && b>=a && c>0 && d>=c) {
                int n=span[0],days=span[1];
                long low=a*n+c*days,high=b*n+d*days;
                String display="숙박비와 식비 합계\n"+range(low,high)
                    +"\n\n1명이 "+n+"박 "+days+"일 머무는 경우로 계산했어요."
                    +"\n\n숙박비  ·  "+range(a*n,b*n)+"\n1박 "+range(a,b)+" × "+n+"박"
                    +"\n\n식비  ·  "+range(c*days,d*days)+"\n하루 세 끼 "+range(c,d)+" × "+days+"일"
                    +"\n\n항공료와 교통비는 제외한 예상 금액이에요. 실제 예약 가격과 다를 수 있어요.";
                if(!q.equals(raw)) display+="\n‘반값’은 ‘방값’으로 이해했어요.";
                String voice="혼자 "+n+"박 "+days+"일 동안 머물면 숙박비와 식비를 합쳐 "+spokenRange(low,high)
                    +(low==high?" 정도가 들어요. ":"로 예상돼요. ")
                    +"숙소는 하룻밤에 "+spokenRange(a,b)+", 식비는 하루 세 끼에 "+spokenRange(c,d)+"로 계산했어요.";
                if(c==d) voice=voice.replace(money(c)+"로 계산했어요.",money(c)+"으로 계산했어요.");
                return new String[]{display,KoreanSpeech.natural(voice)};
            }
        }
        if(budget(q)) {
            text=text.replaceAll("(?<![0-9])[1-9]\\.\\s+(?=예상 비용|총 예상|숙박|숙소|식비|교통|항공)","\n")
                .replaceAll(" +(?=(?:숙소|숙박비|식비|항공권|교통/기타|핵심 팁|결론|가성비 여행|중급형 여행)\\s*(?:[(]|[:：]))","\n\n");
        }
        String display=text.replaceAll("(?<=[.!?])\\s+(?!(?:[0-9]+\\s*원))","\n\n")
            .replaceAll("\\n{3,}","\n\n").trim();
        if(!budget(q) && (text.length()<180 || has(q,"켜|꺼|끄고|도어락|보일러|조명|전등|에어컨"))) return new String[]{text,KoreanSpeech.natural(text)};
        return new String[]{display,KoreanSpeech.brief(display)};
    }
}
