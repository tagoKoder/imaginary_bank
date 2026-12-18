import { ComponentFixture, TestBed } from '@angular/core/testing';

import { AccountLimits } from './account-limits';

describe('AccountLimits', () => {
  let component: AccountLimits;
  let fixture: ComponentFixture<AccountLimits>;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [AccountLimits]
    })
    .compileComponents();

    fixture = TestBed.createComponent(AccountLimits);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  it('should create', () => {
    expect(component).toBeTruthy();
  });
});
