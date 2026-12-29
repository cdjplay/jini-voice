package com.jini.voice;
import java.util.Locale;
final class DocumentName {
    static String clean(String value) {
        String s=value.replace('\\','/');
        return s.substring(s.lastIndexOf('/')+1).replaceAll("[\\p{Cc}\\p{Cf}]","").trim();
    }
    static String select(String display, String segment,String ext) {
        String name=clean(display);
        String alt=clean(segment);
        if (alt.contains(":")) alt=alt.substring(alt.lastIndexOf(':')+1).trim();
        boolean named=alt.toLowerCase(Locale.ROOT).matches(".+\\.(csv|tsv|txt|pdf|xlsx?)");
        if(name.isEmpty() || name.equals(".") || name.equals("..") ||
           (name.equalsIgnoreCase("document.txt") && named && alt.toLowerCase(Locale.ROOT).endsWith(".csv") && ext.equals("csv"))) {
            return named ? alt : "document."+ext;
        }
        return !name.contains(".") && !ext.equals("txt") ? name+"."+ext : name;
    }
}
