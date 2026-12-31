package com.nexoai.ontology.core.net;

import org.springframework.stereotype.Component;

import javax.net.SocketFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;

/**
 * Sockets for drivers that open their connections themselves, such as JDBC. The address is checked
 * against {@link OutboundPolicy} at the moment of the connection, so a changing DNS answer gains nothing.
 * Drivers create the factory by its class name, therefore the policy is static.
 */
public class CheckedSocketFactory extends SocketFactory {

    private static volatile OutboundPolicy policy = new OutboundPolicy(java.util.List.of(), java.util.List.of());

    @Component
    static class PolicyHolder {
        PolicyHolder(OutboundPolicy outboundPolicy) {
            policy = outboundPolicy;
        }
    }

    @Override
    public Socket createSocket() {
        return new Socket() {
            @Override
            public void connect(SocketAddress endpoint, int timeout) throws IOException {
                InetSocketAddress target = (InetSocketAddress) endpoint;
                if (target.isUnresolved()) target = new InetSocketAddress(target.getHostString(), target.getPort());
                if (target.isUnresolved()) throw new java.net.UnknownHostException(target.getHostString());
                policy.checkAddress(target.getHostString(), target.getAddress());
                super.connect(target, timeout);
            }

            @Override
            public void connect(SocketAddress endpoint) throws IOException {
                connect(endpoint, 0);
            }
        };
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        Socket socket = createSocket();
        socket.connect(new InetSocketAddress(host, port));
        return socket;
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        Socket socket = createSocket();
        socket.connect(new InetSocketAddress(host, port));
        return socket;
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return createSocket(host, port);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return createSocket(address, port);
    }
}
