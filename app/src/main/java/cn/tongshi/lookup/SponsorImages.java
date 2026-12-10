package cn.tongshi.lookup;

import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.*;
import java.util.UUID;

/** Copies the original QR image without resampling or recompression. */
final class SponsorImages {
    private SponsorImages() {}
    static void save(Context context,String provider) throws IOException {
        if(!"wechat".equals(provider)&&!"alipay".equals(provider))throw new IOException("未知收款方式");
        String asset="sponsor-"+provider+".jpg";
        String name="电能表速查-"+("wechat".equals(provider)?"微信":"支付宝")+"-"+UUID.randomUUID().toString().substring(0,8)+".jpg";
        if(Build.VERSION.SDK_INT>=29){
            ContentValues values=new ContentValues();values.put(MediaStore.Images.Media.DISPLAY_NAME,name);
            values.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH,Environment.DIRECTORY_PICTURES+"/电能表速查");
            values.put(MediaStore.Images.Media.IS_PENDING,1);
            Uri created=context.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
            if(created==null)throw new IOException("无法创建相册图片");
            boolean success=false;
            try{
                try(InputStream input=context.getAssets().open(asset);OutputStream output=context.getContentResolver().openOutputStream(created)){
                    if(output==null)throw new IOException("无法写入相册");copy(input,output);
                }
                values.clear();values.put(MediaStore.Images.Media.IS_PENDING,0);
                if(context.getContentResolver().update(created,values,null,null)!=1)throw new IOException("无法完成相册保存");
                success=true;
            }finally{if(!success)context.getContentResolver().delete(created,null,null);}
        }else{
            File directory=new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),"电能表速查");
            if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("无法创建相册目录");
            File destination=new File(directory,name);boolean success=false;
            try{
                try(InputStream input=context.getAssets().open(asset);OutputStream output=new FileOutputStream(destination)){copy(input,output);}
                success=true;
            }finally{if(!success)destination.delete();}
            MediaScannerConnection.scanFile(context,new String[]{destination.getAbsolutePath()},new String[]{"image/jpeg"},null);
        }
    }
    private static void copy(InputStream input,OutputStream output) throws IOException{
        byte[] buffer=new byte[16384];int length;while((length=input.read(buffer))!=-1)output.write(buffer,0,length);output.flush();
    }
}
