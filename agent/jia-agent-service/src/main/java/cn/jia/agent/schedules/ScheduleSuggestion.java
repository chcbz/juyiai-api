package cn.jia.agent.schedules;

import java.util.regex.Pattern;
import java.util.Locale;

/** Recognition only. No billing terms, file refs, execution capability or command. */
public record ScheduleSuggestion(String messageId,String kind,String unit,Integer day,String time,String instruction) {
    private static final String HOUR="([0-9]{1,2}|[一二两三四五六七八九十]|十[一二三四五六七八九]|二十[一二三]?)";
    private static final String CLOCK="(早上|上午|中午|下午|晚上|凌晨)?"+HOUR+"(?:[:：]([0-5][0-9])|[点时](半|[0-5]?[0-9]分)?)";
    private static final Pattern CREATE=Pattern.compile("(?:请)?(?:以后|今后)?(?:请|帮我)?(每天|每日|每周([一二三四五六日天])|每月([1-9]|[12][0-9]|3[01])[号日]|明天) *"+CLOCK+"[，, ]*(.+)");
    private static final Pattern EDIT=Pattern.compile("(?:请)?(?:以后|今后)(?:改为|改到|调整到) *"+CLOCK+"[。]?");
    private static final Pattern AMBIGUOUS=Pattern.compile("[?？]|不要|取消|如果|是否|可否|能否|可以吗|吗|别再|暂停|停止|或者|每[天日周月]|明天|[:：]|[点时]半|[一二三四五六七八九十0-9][点时]|^[半分秒和或到至0-9]|费用|扣费|授权|预算|[0-9]文");
    static ScheduleSuggestion parse(String id,String text,boolean editable) {
        if(text==null || text.length()>500)return null;
        var m=EDIT.matcher(text.strip());boolean edit=editable && m.matches();
        if(!edit) {m=CREATE.matcher(text.strip());if(!m.matches())return null;}
        int offset=edit?0:3;
        String period=m.group(offset+1),raw=m.group(offset+2),minute=m.group(offset+3),tail=m.group(offset+4);
        int hour=hour(raw);
        if(hour>23 || period!=null && hour>12)return null;
        if(period!=null) {
            if(hour==0 && !period.equals("凌晨"))return null;
            switch(period) {
                case "下午","晚上" -> {if(hour<12)hour+=12;else if(period.equals("晚上"))return null;}
                case "中午" -> {if(hour==1)hour=13;else if(hour<11)return null;}
                case "凌晨" -> {if(hour==12)hour=0;else if(hour>5)return null;}
                default -> {if(hour==12)return null;}
            }
        }
        int min=minute!=null?Integer.parseInt(minute):tail==null?0:tail.equals("半")?30:Integer.parseInt(tail.substring(0,tail.length()-1));
        String time=String.format(Locale.ROOT,"%02d:%02d",hour,min);
        if(edit)return new ScheduleSuggestion(id,"COMMISSION_RESCHEDULE",null,null,time,null);
        String instruction=m.group(8).strip().replaceFirst("^(?:给我|帮我|请)","");
        if(instruction.length()<2 || AMBIGUOUS.matcher(instruction).find())return null;
        String unit=m.group(2)!=null?"WEEKS":m.group(3)!=null?"MONTHS":m.group(1).equals("明天")?"ONCE":"DAYS";
        Integer day=null;
        if(m.group(2)!=null)day="一二三四五六日".indexOf(m.group(2).replace('天','日'))+1;
        if(m.group(3)!=null)day=Integer.valueOf(m.group(3));
        return new ScheduleSuggestion(id,"COMMISSION_CREATE",unit,day,time,instruction);
    }
    private static int hour(String s) {
        if(Character.isDigit(s.charAt(0)))return Integer.parseInt(s);
        String digits="零一二三四五六七八九";s=s.replace('两','二');
        if(!s.contains("十"))return digits.indexOf(s);
        return (s.startsWith("二")?20:10)+(s.endsWith("十")?0:digits.indexOf(s.charAt(s.length()-1)));
    }
}
