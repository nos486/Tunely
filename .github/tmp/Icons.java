import java.awt.*; import java.awt.image.*; import java.io.*; import javax.imageio.ImageIO;
public class Icons { public static void main(String[] a) throws Exception {
  Toolkit.getDefaultToolkit(); Frame f=new Frame(); f.addNotify();
  String[] apps={"/Applications/Safari.app","/System/Applications/Mail.app","/System/Applications/Calculator.app","/Applications/Google Chrome.app","/Applications/Firefox.app","/Applications/Xcode.app","/usr/bin/git"};
  BufferedImage out=new BufferedImage(110*apps.length,220,BufferedImage.TYPE_INT_RGB); Graphics2D g=out.createGraphics(); g.setColor(Color.GRAY); g.fillRect(0,0,2000,300);
  for(int i=0;i<apps.length;i++){ System.out.println(apps[i]+" "+new File(apps[i]).exists());
    javax.swing.Icon old=javax.swing.filechooser.FileSystemView.getFileSystemView().getSystemIcon(new File(apps[i]),32,32); System.out.println("  old "+old);
    if(old!=null) old.paintIcon(f,g,i*110+30,30);
    Object c=Class.forName("sun.lwawt.macosx.CImage").getMethod("getCreator").invoke(null);
    Thread t=new Thread(()->{try{ long s=System.nanoTime();
      Image im=(Image)c.getClass().getMethod("createImageOfFile",String.class,int.class,int.class).invoke(c,apps[0].isEmpty()?"":currentApp,96,96);
      System.out.println("  new "+im+" "+(System.nanoTime()-s)/1000000+"ms"); img=im;}catch(Throwable e){e.printStackTrace(System.out);} });
    currentApp=apps[i]; t.start(); t.join(); if(img!=null) g.drawImage(img,i*110+7,115,96,96,null); }
  ImageIO.write(out,"png",new File(a[0])); System.exit(0);
} static volatile String currentApp; static volatile Image img; }
