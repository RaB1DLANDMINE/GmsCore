/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.tapandpay.internal.firstparty;

import android.os.Parcel;
import androidx.annotation.NonNull;
import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

/** ITapAndPayService#enablePayOnWear (txn 32). Layout from GMS 26.44.32 writeToParcel: 2 long, 3 String. */
@SafeParcelable.Class
public class EnablePayOnWearRequest extends AbstractSafeParcelable {
    @Field(2)
    public long durationMillis;
    @Field(3)
    public String cardId;

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<EnablePayOnWearRequest> CREATOR = findCreator(EnablePayOnWearRequest.class);
}
