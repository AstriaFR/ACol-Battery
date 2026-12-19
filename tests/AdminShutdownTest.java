package cn.astriafr.acobattery.daemon;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;

public final class AdminShutdownTest {
    public static void main(String[] args)throws Exception{
        EOFException missingReply=new EOFException("shutdown reply missing");
        Admin.awaitShutdown(() -> {},missingReply);

        IOException rejected=new IOException("shutdown rejected");
        SocketTimeoutException timeout=new SocketTimeoutException("recorder still running");
        try{
            Admin.awaitShutdown(() -> {throw timeout;},rejected);
            throw new AssertionError("wait failure swallowed");
        }catch(SocketTimeoutException failure){
            if(failure!=timeout||failure.getSuppressed().length!=1||failure.getSuppressed()[0]!=rejected)
                throw new AssertionError("original shutdown error missing",failure);
        }

        IOException waitOnly=new IOException("wait failed after successful reply");
        try{
            Admin.awaitShutdown(() -> {throw waitOnly;},null);
            throw new AssertionError("wait failure swallowed");
        }catch(IOException failure){
            if(failure!=waitOnly||failure.getSuppressed().length!=0)
                throw new AssertionError("unrelated shutdown error attached",failure);
        }
        System.out.println("AdminShutdownTest passed");
    }
}
