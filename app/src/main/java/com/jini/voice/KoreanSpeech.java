package com.jini.voice;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Plain Korean for the voice channel. The original display text stays separate. */
public final class KoreanSpeech {
    private KoreanSpeech() {}
    private static final String NUM = "\\d+(?:\\.\\d+)?";
    private static final String UNIT = "(?:천|만|억)?\\s*(?:원|달러|바트)|퍼센트|도|킬로미터|분|시간|시|일|박|명|개|월|년|만|억|천";
    private static final Pattern RANGE=Pattern.compile("("+NUM+")\\s*("+UNIT+")?\\s*[~～∼–—]\\s*("+NUM+")\\s*("+UNIT+")?");
    private static final Pattern CLOCK=Pattern.compile("(?<![\\d:])([01]?\\d|2[0-3]):([0-5]\\d)(?![\\d:])");
    private static final Pattern LABEL=Pattern.compile("^([가-힣A-Za-z ]{1,16})\\s*[:：]\\s*(.+)$");

    private interface Convert { String apply(Matcher m); }
    private static String map(Pattern p,String s,Convert f) {
        Matcher m=p.matcher(s);
        StringBuffer out=new StringBuffer();
        while(m.find()) m.appendReplacement(out,Matcher.quoteReplacement(f.apply(m)));
        m.appendTail(out);
        return out.toString();
    }
    private static String topic(String word) {
        char c=word.charAt(word.length()-1);
        if(c<'가' || c>'힣') return ", ";
        return (c-'가')%28==0?"는 ":"은 ";
    }
    private static String interval(Matcher m) {
        String a=m.group(2), b=m.group(4);
        if(a==null || (b!=null && b.startsWith(a) && a.matches("만|천|억"))) a=b;
        if(b==null) b=a;
        if(a==null) a=b="";
        return m.group(1)+a+(a.matches("시|월|일|년")?"부터 ":"에서 ")+m.group(3)+b;
    }
    private static String phrase(String line) {
        String s=line.trim().replaceFirst("^(?:[0-9]{1,2}[.)]\\s+|[•▪●◆▶]+\\s*|[-*]\\s+)","").trim();
        if(s.isEmpty()) return "";
        s=s.replaceFirst("^(?:핵심 요약|요약|결론|답변|핵심 팁|참고 사항|핵심 내용|참고|예상 비용 내역)\\s*[:：]\\s*","");
        Matcher m=LABEL.matcher(s);
        if(m.matches()) {
            String key=m.group(1).trim(),value=m.group(2).trim();
            if(!key.isEmpty() && value.matches(".*(?:원|달러|바트|도|퍼센트|명|개|시간|분|시|일|박|킬로미터)[.]?")) {
                s=key+topic(key)+value.replaceFirst("[.]$","")+"입니다.";
            } else if(!key.isEmpty()) s=key+", "+value;
        }
        return s;
    }
    public static String natural(String input) {
        String s=input.replace("\r","\n").replace("\\~","~")
            .replaceAll("(?s)\\x60{3}.*?\\x60{3}"," ")
            .replaceAll("!?\\[([^\\]]*)\\]\\(https?://[^)]+\\)","$1")
            .replaceAll("(?i)(?:https?://|www\\.)\\S+"," ")
            .replaceAll("(?m)^\\s*(?:출처|참고 링크|관련 링크)\\s*[:：].*$"," ")
            .replaceAll("\\[(?:출처\\s*)?\\d+(?:[, ]+\\d+)*\\]"," ")
            .replaceAll("[\\x{1F000}-\\x{1FAFF}\\u2600-\\u27BF\\uFE0F\\u200D]"," ")
            .replaceAll("(?m)^\\s*#{1,6}\\s*","")
            .replaceAll("\\*{2,}|__+|\\x60","")
            .replaceAll("(?<=\\d),(?=\\d{3}(?!\\d))","")
            .replaceAll("(?<!\\d)(\\d{4})[-./](\\d{1,2})[-./](\\d{1,2})(?!\\d)","$1년 $2월 $3일")
            .replaceAll("(?<=\\d)\\s*(?:°\\s*[Cc]|℃)","도")
            .replaceAll("(?<=\\d)\\s*%","퍼센트")
            .replaceAll("(?<=\\d)\\s*km/h","킬로미터 매시")
            .replaceAll("(?<=\\d)\\s*km\\b","킬로미터")
            .replaceAll("(?<!\\d)[−-](?=\\d+(?:\\.\\d+)?도)","영하 ")
            .replaceAll("(?<!\\d)[−-](?=\\d)","마이너스 ")
            .replaceAll("(?<=\\d)\\s*[-–]\\s*(?=\\d+(?:\\.\\d+)?(?:만 원|만원|퍼센트|도|시간|박))","~");
        s=map(CLOCK,s,m->Integer.parseInt(m.group(1))+"시"+("00".equals(m.group(2))?"":" "+Integer.parseInt(m.group(2))+"분"));
        s=map(RANGE,s,KoreanSpeech::interval);
        s=s.replaceAll("마이너스 (\\d+(?:\\.\\d+)?)도","영하 $1도")
            .replaceAll("(\\d+)월\\s*0([1-9])일","$1월 $2일")
            .replaceAll("년\\s*0([1-9])월","년 $1월")
            .replaceAll("(?<=\\d)\\s*[xX×*]\\s*(?=\\d)"," 곱하기 ")
            .replaceAll("(?<=\\d)\\s*[/÷]\\s*(?=\\d)"," 나누기 ")
            .replaceAll("(?<=\\d)\\s*\\+\\s*(?=\\d)"," 더하기 ")
            .replaceAll("(?<=\\d)\\s*-\\s*(?=\\d)"," 빼기 ")
            .replaceAll("(?<=[013678])\\s*=\\s*(?=\\d)","은 ")
            .replaceAll("(?<=[2459])\\s*=\\s*(?=\\d)","는 ")
            .replaceAll("(?<=\\d)\\.(?=\\d)","점 ")
            .replaceAll("(?m)^\\s*\\[(?:HTTP\\s*\\d+|[MP]\\d+)\\]\\s*","")
            .replaceAll("(?<!\\d)\\b[1-9]\\.\\s+(?=[가-힣])","\n")
            .replaceAll("[|•▪◆]+","\n")
            .replaceAll("[()\\[\\]{}<>「」『』“”‘’\"'※#_\\\\]"," ")
            .replaceAll("[·;/→]+",", ")
            .replaceAll("[^\\p{L}\\p{N}.,?!:：\\s]"," ")
            .replaceAll("[ \\t]+"," ").trim();
        StringBuilder out=new StringBuilder();
        for(String line:s.split("\\n+")) {
            String part=phrase(line);
            if(part.isEmpty()) continue;
            if(out.length()>0) out.append(".!?,".indexOf(out.charAt(out.length()-1))>=0?" ":". ");
            out.append(part);
        }
        String result=out.toString().replaceAll("([0-9]+)(만|천|억)\\s+원","$1$2 원").replaceAll("[:：]",", ").replaceAll("\\s+([,?.!])","$1")
            .replaceAll("[, ]*([.!?])[, ]*","$1 ").replaceAll(",(?:\\s*,)+",",").replaceAll("\\s+"," ").trim();
        return result.matches(".*[\\p{L}\\p{N}].*")?result:"";
    }
    public static String brief(String input) {
        String speech=natural(input);
        if(speech.isEmpty()) return "자세한 내용은 화면에서 확인해 주세요.";
        if(speech.length()<=165) return speech;
        StringBuilder out=new StringBuilder();
        int count=0;
        for(String part:speech.split("(?<=[.!?])\\s+")) {
            if(part.isEmpty()) continue;
            if(out.length()+part.length()>210 || count>=3) break;
            if(out.length()>0) out.append(" ");
            out.append(part);
            count++;
        }
        if(out.length()==0) return "답변이 길어서 화면에 정리해 뒀어요.";
        if(out.length()+35<speech.length()) out.append(" 자세한 내용은 화면에서 확인해 주세요.");
        return out.toString();
    }
}
