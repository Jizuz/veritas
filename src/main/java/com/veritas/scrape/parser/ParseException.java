package com.veritas.scrape.parser;

/** 解析失败信号：整轮丢弃（spec「文本协议解析失败」）。 */
public class ParseException extends java.text.ParseException {

  public ParseException(String message) {
    super(message, 0);
  }
}
