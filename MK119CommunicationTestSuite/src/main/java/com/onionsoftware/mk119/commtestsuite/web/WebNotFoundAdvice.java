package com.onionsoftware.mk119.commtestsuite.web;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.ModelAndView;

import javax.persistence.EntityNotFoundException;
import javax.servlet.http.HttpServletRequest;

/**
 * 화면(WebController)에서 없는 장비·시뮬레이션·에러를 열면 404 화면을 낸다.
 * 예전에는 EntityNotFoundException 이 500 으로 올라가 Whitelabel 페이지와 ERROR 스택이 남았다
 * (지운 장비의 편집기를 북마크나 뒤로 가기로 여는 일이 흔하다). REST 쪽은 건드리지 않는다.
 */
@ControllerAdvice(assignableTypes = WebController.class)
public class WebNotFoundAdvice {

    @ExceptionHandler(EntityNotFoundException.class)
    public ModelAndView notFound(HttpServletRequest request) {
        ModelAndView mv = new ModelAndView("error");
        mv.setStatus(HttpStatus.NOT_FOUND);
        mv.addObject("status", 404);
        mv.addObject("error", "Not Found");
        mv.addObject("message", "It may have been deleted.");
        mv.addObject("path", request.getRequestURI());
        return mv;
    }
}
