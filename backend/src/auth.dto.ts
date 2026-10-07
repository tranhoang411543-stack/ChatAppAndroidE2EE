import { Type } from "class-transformer";
import {
  IsEmail,
  IsNotEmpty,
  IsOptional,
  IsString,
  IsUUID,
  Length,
  Matches,
  Max,
  MaxLength,
  Min,
  ValidateNested,
} from "class-validator";

export class DeviceRegistrationDto {
  @IsUUID()
  deviceId!: string;

  @IsString()
  @Length(1, 80)
  label!: string;

  @Min(1)
  @Max(1000000)
  keyVersion!: number;

  @IsString()
  @IsNotEmpty()
  @MaxLength(1024)
  agreementPublicKey!: string;

  @IsString()
  @IsNotEmpty()
  @MaxLength(1024)
  signingPublicKey!: string;

  @IsString()
  @IsNotEmpty()
  @MaxLength(1024)
  publicKeySignature!: string;

  @Matches(/^[A-Za-z0-9_-]{43}$/)
  fingerprint!: string;
}

export class RegisterDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;

  @Matches(/^[A-Za-z0-9_]{3,32}$/)
  handle!: string;

  @IsString()
  @Length(1, 80)
  displayName!: string;

  @IsString()
  @Length(12, 128)
  password!: string;

  @ValidateNested()
  @Type(() => DeviceRegistrationDto)
  device!: DeviceRegistrationDto;
}

export class LoginDto {
  @IsString()
  @Length(1, 254)
  identifier!: string;

  @IsString()
  @Length(1, 128)
  password!: string;

  @IsUUID()
  deviceId!: string;

  @IsOptional()
  @ValidateNested()
  @Type(() => DeviceRegistrationDto)
  device?: DeviceRegistrationDto;
}

export class EmailVerificationConfirmDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;

  @Matches(/^[0-9]{6}$/)
  code!: string;
}

export class EmailVerificationResendDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;
}

export class RefreshDto {
  @IsString()
  @Length(1, 256)
  refreshToken!: string;
}

export class PasswordResetRequestDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;
}

export class PasswordResetConfirmDto {
  @IsEmail()
  @MaxLength(254)
  email!: string;

  @Matches(/^[0-9]{6}$/)
  code!: string;

  @IsString()
  @Length(12, 128)
  newPassword!: string;
}

export class ChangePasswordDto {
  @IsString()
  @Length(1, 128)
  currentPassword!: string;

  @IsString()
  @Length(12, 128)
  newPassword!: string;
}

export class PhoneVerificationRequestDto {
  @IsString()
  @Length(1, 40)
  phone!: string;
}

export class PhoneVerificationConfirmDto {
  @Matches(/^[0-9]{6}$/)
  code!: string;
}
