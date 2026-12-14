package main

import (
	"context"
	"errors"
	"flag"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

func localAddress(value string) bool {
	host, port, err := net.SplitHostPort(value)
	address := net.ParseIP(host)
	number, portErr := strconv.Atoi(port)
	return err == nil && address != nil && address.IsLoopback() && portErr == nil && number >= 0 && number <= 65535
}

func normalizeOrigin(input string) (string, error) {
	u, err := url.Parse(input)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil ||
		(u.Path != "" && u.Path != "/") || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" ||
		u.RawPath != "" || u.Opaque != "" || strings.ContainsAny(u.Host, "\\ \t\r\n") {
		return "", errors.New("origin must be a canonical HTTPS origin")
	}
	if u.Port() == "443" {
		return "", errors.New("omit the default HTTPS port from the origin")
	}
	if u.Host != strings.ToLower(u.Host) {
		return "", errors.New("origin host must be lowercase")
	}
	return "https://" + u.Host, nil
}

func serve(args []string) error {
	flags := flag.NewFlagSet("serve", flag.ContinueOnError)
	dbPath := flags.String("db", "", "absolute database path")
	listen := flags.String("listen", "127.0.0.1:18794", "loopback listen address")
	syncConfig := flags.String("sync-config", "", "private desktop library configuration file")
	if err := flags.Parse(args); err != nil {
		return err
	}
	if flags.NArg() != 0 || !localAddress(*listen) {
		return errors.New("listen address must be a loopback IP and port")
	}
	if !filepath.IsAbs(*dbPath) {
		return errors.New("an absolute private --db path is required")
	}
	db, err := openStore(*dbPath)
	if err != nil {
		return err
	}
	service := newRelayService(db)
	if err := service.configureDesktop(*syncConfig); err != nil {
		return err
	}
	listener, err := net.Listen("tcp", *listen)
	if err != nil {
		return err
	}
	defer listener.Close()
	server := &http.Server{Handler: service.handler(), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 80 * time.Second,
		WriteTimeout: 80 * time.Second, IdleTimeout: 45 * time.Second, MaxHeaderBytes: 16 << 10,
		ErrorLog: log.New(io.Discard, "", 0)}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	done := make(chan struct{})
	go func() {
		<-ctx.Done()
		c, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = server.Shutdown(c)
		close(done)
	}()
	log.Printf("relay service listening on %s", listener.Addr())
	if err := server.Serve(listener); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	<-done
	return nil
}

func main() {
	var err error
	if len(os.Args) <= 1 || os.Args[1] != "serve" {
		err = errors.New("usage: account serve")
	} else {
		err = serve(os.Args[2:])
	}
	if err != nil {
		log.Print(err)
		os.Exit(1)
	}
}
