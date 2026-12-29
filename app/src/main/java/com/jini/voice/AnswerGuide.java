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
    private static final String STYLE="\n첫 문장에 질문의 답을 바로 말해 주세요. 이어서 꼭 필요한 이유나 근거를 한두 문장으로 자연스럽게 연결하세요. 주어와 서술어를 맞추고, 명사로 끊지 말고 부드러운 해요체로 끝내세요. 표나 기호 목록 대신 짧은 문단으로 쓰세요. 필요한 수치와 단위는 정확하게 유지하세요. 풀 수 없으면 억지로 답을 만들지 말고 어디에서 막혔는지 설명해 주세요.";
    public static String mediaRequest(String s) {
        if(s.length()>3200 || has(s,"검산|원문|글자|그대로|번역|표로|코드|추출|정답만")) return s;
        return s+STYLE;
    }
    public static String request(String raw) {
        String s=question(raw);
        if(s.length()>500) return raw;
        if(!budget(s)) {
            if(has(s,"켜|꺼|끄고|닫아|열어|조명|전등|도어락|에어컨|온도|예약|알람|음량|볼륨|날씨|시각|몇 시|토큰|문자|일정|TV|티비|사용량|코드|원문|번역|그대로|표로|정답만")) return raw;
            if(has(s,"설명|비교|문제|풀어|풀이|어떻게|어떤|뭐야|왜|이유|방법|차이|추천|정리|무엇|장점|단점|알려|얼마|어디|뜻이"))
                return s+STYLE;
            return raw;
        }
        int[] span=stay(s);
        if(span!=null) return s+"\n혼자 "+span[0]+"박 "+span[1]+"일로 가정합니다. 숙박과 식비만 원화로 추정해 주세요. "
            +"첫 문장에서 합계 범위와 가정을 짧게 설명하고, 아래 네 항목을 각각 원 단위 정수로 적어 주세요. "
            +"숙박 하한 N원. 숙박 상한 N원. 식비 하한 N원. 식비 상한 N원. "
            +"숙박은 보통 숙소 한 객실의 1박 요금, 식비는 현지 식당에서 하루 세 끼를 합친 하루치입니다. "
            +"N은 숫자로 바꾸고 만원 표기나 표, 링크, 관광 정보는 빼세요. 추정이 어려우면 필요한 조건을 한 가지 질문하세요.";
        return s+"\n사람에게 말하듯 첫 두 문장에 요청한 비용과 인원, 기간 기준을 먼저 알려 주세요. "
            +"물어본 항목만 한 문장씩 정리하고, 포함 범위와 추정 여부를 밝혀 주세요. "
            +"숙박은 박수, 식비는 끼니 수와 일수로 계산하고 합계를 검산하세요. 표, 링크, 이모지, 할인 팁은 생략하세요.";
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
