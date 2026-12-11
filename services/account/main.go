package main

import (
	"context"
	"errors"
	"flag"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"syscall"
	"time"
)

func localAddress(value string) bool {
	host, port, err := net.SplitHostPort(value)
	address := net.ParseIP(host)
	number, portErr := strconv.Atoi(port)
	return err == nil && address != nil && address.IsLoopback() && portErr == nil && number >= 0 && number <= 65535
}

func serviceStore(path string) (*store, error) {
	if !filepath.IsAbs(path) {
		return nil, errors.New("an absolute private --db path is required")
	}
	return openStore(path)
}

func serve(args []string) error {
	flags := flag.NewFlagSet("serve", flag.ContinueOnError)
	dbPath := flags.String("db", "", "absolute database path")
	listen := flags.String("listen", "127.0.0.1:18794", "loopback listen address")
	trustProxy := flags.Bool("trust-proxy", false, "use the loopback proxy's overwritten X-Real-IP header")
	syncConfig := flags.String("sync-config", "", "desktop tunnel mapping file")
	if err := flags.Parse(args); err != nil {
		return err
	}
	if flags.NArg() != 0 || !localAddress(*listen) {
		return errors.New("listen address must be a loopback IP and port")
	}
	db, err := serviceStore(*dbPath)
	if err != nil {
		return err
	}
	service := newRelayService(db, *trustProxy, time.Now)
	if err := service.configureSync(*syncConfig); err != nil {
		return err
	}
	listener, err := net.Listen("tcp", *listen)
	if err != nil {
		return err
	}
	defer listener.Close()
	server := &http.Server{Handler: service.handler(), ReadHeaderTimeout: 5 * time.Second,
		IdleTimeout: 45 * time.Second, MaxHeaderBytes: 16 << 10,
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
	if len(os.Args) <= 1 {
		err = errors.New("usage: account serve")
	} else {
		switch os.Args[1] {
		case "serve":
			err = serve(os.Args[2:])
		default:
			err = errors.New("usage: account serve")
		}
	}
	if err != nil {
		log.Print(err)
		os.Exit(1)
	}
}
