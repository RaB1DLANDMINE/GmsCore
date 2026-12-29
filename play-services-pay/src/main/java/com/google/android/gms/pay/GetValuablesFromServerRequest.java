package com.google.android.gms.pay;

import android.os.Parcel;
import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

@SafeParcelable.Class
public class GetValuablesFromServerRequest extends AbstractSafeParcelable {
    // layout from GMS 26.44.32 writeToParcel
    @Field(1)
    public android.accounts.Account account;
    @Field(2)
    public int mode;
    @Field(3)
    public boolean flag3;


    @Override
    public void writeToParcel(Parcel out, int flags) {
        CREATOR.writeToParcel(this, out, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GetValuablesFromServerRequest> CREATOR = findCreator(GetValuablesFromServerRequest.class);
}
