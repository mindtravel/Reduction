package main

import (
	"embed"
	"html/template"
	"net/http"
)

//go:embed web/*
var web embed.FS

var accountPage = template.Must(template.ParseFS(web, "web/account.html"))

func (s *accountService) webPage(name string) http.HandlerFunc {
	return func(w http.ResponseWriter, _ *http.Request) {
		mode, title := "login", "登录 Reduction"
		switch name {
		case "activate.html":
			mode, title = "activate", "激活 Reduction 账号"
		case "device.html":
			mode, title = "device", "登录并授权设备"
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_ = accountPage.Execute(w, struct{ Mode, Title string }{mode, title})
	}
}

func (s *accountService) webAsset(name, contentType string) http.HandlerFunc {
	data, err := web.ReadFile("web/" + name)
	if err != nil {
		panic(err)
	}
	return func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", contentType)
		_, _ = w.Write(data)
	}
}
